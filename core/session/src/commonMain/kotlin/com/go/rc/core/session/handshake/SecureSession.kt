package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.SealedChannelException
import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.session.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** 本机在会话中的角色。 */
enum class SessionRole {
    CONTROLLER,
    CONTROLLED,
}

/** 握手确认过的对端：[publicKey] 已经 identity-proof 验证；[address] 是消息来源（经服务器时为服务器认证的设备码）。 */
class VerifiedPeer(
    val address: PeerAddress,
    val publicKey: ByteArray,
    /** 对方自报的名称与平台，仅用于显示。 */
    val name: String,
    val platform: DevicePlatform,
) {
    /** 服务器认证过的设备码；局域网直连的对端没有。 */
    val deviceId: DeviceId? get() = address.verifiedDeviceId
}

/**
 * 握手完成后的加密会话（docs/03 §6.3）：之后的 offer / answer / candidate / bye 都经 [send] 加密发送、从 [incoming] 解密收取。
 *
 * - 收到的消息必须 seq 严格递增且通过 AES-GCM 认证，否则按 [CloseReason.SECURITY_VIOLATION] 立即结束；
 * - 对方发来 [SealedBody.Bye] 或 reject 时以 [CloseReason.REMOTE_HANGUP] 结束，本方 [close] 以 [CloseReason.LOCAL_HANGUP] 结束；
 * - 结束后方向密钥立即清零，[ended] 给出原因。
 */
class SecureSession internal constructor(
    val sessionId: String,
    val role: SessionRole,
    val peer: VerifiedPeer,
    /** 被控端最终授予的权限（accepted.granted）。 */
    val granted: Set<SessionPermission>,
    /** 双方身份公钥的安全码（docs/03 §6.5）。 */
    val safetyNumber: String,
    private val channel: PeerChannel,
    private val sealed: SealedChannel,
    scope: CoroutineScope,
    /** 被控端：对方申请过、本机支持的权限；其中没有授予的就是用户拒绝的。主控端不知道，与 [granted] 相同。 */
    val requested: Set<SessionPermission> = granted,
    /** 被控端：本机用户在确认窗口里点了接受。免确认的（固定密码、信任的设备等）为 false。 */
    val confirmed: Boolean = false,
) {
    private val log = Logger("session")
    private val sendMutex = Mutex()
    private val inbox = Channel<SealedBody>(Channel.BUFFERED)
    private val mutableEnded = MutableStateFlow<CloseReason?>(null)

    /** 会话结束的原因；进行中为 null。 */
    val ended: StateFlow<CloseReason?> = mutableEnded.asStateFlow()

    /** 解密后的对端消息（不含 bye，bye 体现在 [ended]）。只能有一个收集者；会话结束时流结束。 */
    val incoming: Flow<SealedBody> = inbox.receiveAsFlow()

    init {
        scope.launch { receiveLoop() }
    }

    /** 加密并发送；会话已结束或信令离线时返回 false。 */
    suspend fun send(body: SealedBody): Boolean =
        sendMutex.withLock {
            // 加密与发送放在同一把锁里：seq 的顺序就是发出的顺序，对方不会因乱序把正常消息当成重放。
            if (mutableEnded.value != null) return false
            val frame = sealed.seal(ProtocolJson.encodeToString(SealedBody.serializer(), body).encodeToByteArray())
            channel.send(PeerMessage.Sealed(sessionId, frame.seq, Base64Url.encode(frame.ciphertext)))
        }

    /** 本方结束会话：通知对方（bye）后清理。可以重复调用。 */
    suspend fun close(reason: String = "hangup") {
        if (mutableEnded.value != null) return
        withContext(NonCancellable) {
            send(SealedBody.Bye(reason))
            finish(CloseReason.LOCAL_HANGUP)
        }
    }

    /**
     * 本方因传输或安全问题中止会话（如 DTLS 指纹与已认证 SDP 不一致，docs/03 §6.6）：通知对方后以 [reason] 结束，
     * 界面据此提示原因；[CloseReason.SECURITY_VIOLATION] 不得自动重试。
     */
    internal suspend fun abort(
        reason: CloseReason,
        byeReason: String,
    ) {
        if (mutableEnded.value != null) return
        withContext(NonCancellable) {
            send(SealedBody.Bye(byeReason))
            finish(reason)
        }
    }

    // 管道关闭（本方 close 注销了路由）时 receive 返回 null，循环随之结束。
    private suspend fun receiveLoop() {
        try {
            while (true) {
                val message = channel.receive() ?: return
                if (!handle(message)) return
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "会话消息处理异常，结束会话" }
            finish(CloseReason.PROTOCOL_ERROR)
        }
    }

    /** 处理一条对端消息；返回 false 表示会话已结束。 */
    private suspend fun handle(message: PeerMessage): Boolean {
        when (message) {
            is PeerMessage.Sealed -> {
                val body =
                    when (val opened = open(message)) {
                        Opened.Rejected -> return false
                        Opened.Unknown -> return true
                        is Opened.Body -> opened.body
                    }
                if (body is SealedBody.Bye) {
                    log.i { "对方结束会话 ${Redact.sessionId(sessionId)}" }
                    finish(CloseReason.REMOTE_HANGUP)
                    return false
                }
                try {
                    inbox.send(body)
                } catch (_: ClosedSendChannelException) {
                    return false
                }
                return true
            }

            is PeerMessage.Reject -> {
                finish(CloseReason.REMOTE_HANGUP)
                return false
            }

            else -> {
                // 认证完成后不应再出现明文握手消息：按协议错误结束，不继续信任这条通道。
                log.w { "会话中收到明文握手消息 ${message::class.simpleName}，结束会话" }
                finish(CloseReason.PROTOCOL_ERROR)
                return false
            }
        }
    }

    /** 解密一条 Sealed：失败时结束会话；同一主版本内新增、本端不认识的消息类型跳过（docs/03 §2）。 */
    private suspend fun open(message: PeerMessage.Sealed): Opened {
        val plaintext =
            sendMutex.withLock {
                if (mutableEnded.value != null) return Opened.Rejected
                try {
                    val ciphertext =
                        Base64Url.decode(message.ciphertext)
                            ?: throw SealedChannelException(SealedChannelException.Reason.AUTHENTICATION_FAILED)
                    sealed.open(message.seq, ciphertext)
                } catch (e: SealedChannelException) {
                    log.w { "Sealed 消息无效（${e.reason}），按安全违规结束会话" }
                    null
                }
            }
        if (plaintext == null) {
            finish(CloseReason.SECURITY_VIOLATION)
            return Opened.Rejected
        }
        return try {
            Opened.Body(ProtocolJson.decodeFromString(SealedBody.serializer(), plaintext.decodeToString()))
        } catch (_: SerializationException) {
            log.d { "跳过无法识别的 Sealed 消息" }
            Opened.Unknown
        } catch (_: IllegalArgumentException) {
            log.d { "跳过无法识别的 Sealed 消息" }
            Opened.Unknown
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun finish(reason: CloseReason) {
        val first =
            sendMutex.withLock {
                if (mutableEnded.value != null) {
                    false
                } else {
                    sealed.destroy()
                    mutableEnded.value = reason
                    true
                }
            }
        if (!first) return
        log.i { "会话 ${Redact.sessionId(sessionId)} 结束：$reason" }
        inbox.close()
        channel.close()
    }

    private sealed interface Opened {
        data object Rejected : Opened

        data object Unknown : Opened

        class Body(
            val body: SealedBody,
        ) : Opened
    }
}
