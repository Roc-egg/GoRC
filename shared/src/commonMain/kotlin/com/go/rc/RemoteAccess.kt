package com.go.rc

import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.log.Log
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.handshake.ApprovalPrompt
import com.go.rc.core.session.handshake.ApprovalRequest
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.PeerEnvelope
import com.go.rc.core.session.handshake.PeerTransport
import com.go.rc.core.signal.Rendezvous
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 握手消息经信令服务器 relay 收发（docs/03 §5.2）：服务器按已认证身份填写来源，[PeerEnvelope.from] 不可伪造。
 * 经公共服务器时来源由消息签名的公钥算出（§5.4）。
 */
internal class SignalPeerTransport(
    private val signal: Rendezvous,
) : PeerTransport {
    override suspend fun send(
        to: PeerAddress,
        message: PeerMessage,
    ): Boolean {
        val target = (to as? PeerAddress.Relay)?.deviceId ?: return false
        return try {
            signal.sendRelay(target, message)
        } catch (e: IllegalArgumentException) {
            Log.w(LOG_TAG, e) { "对端消息超过信令消息上限，未发送" }
            false
        }
    }

    override val incoming: Flow<PeerEnvelope> = signal.relays.map { PeerEnvelope(PeerAddress.Relay(it.from), it.message) }

    private companion object {
        const val LOG_TAG = "app"
    }
}

/**
 * 本机的临时密码（docs/03 §7、docs/01 §8.1）：启动时生成，“刷新”或每次被控会话结束后更换，旧密码立即作废。
 *
 * 密码明文只在内存里给首页显示；被控端握手只用 SPAKE2+ 验证值（salt、w0、L），同样只在内存，不落盘。
 */
internal class TemporaryPassword(
    private val crypto: CryptoProvider,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val mutablePassword = MutableStateFlow<String?>(null)
    private val verifier = MutableStateFlow<PasswordVerifier?>(null)

    /** 当前临时密码；生成中为 null。 */
    val password: StateFlow<String?> = mutablePassword.asStateFlow()

    /** 被控端握手取用的验证值。 */
    fun currentVerifier(): PasswordVerifier? = verifier.value

    /** 生成新密码并作废旧的。Argon2id 在后台线程计算。 */
    fun refresh() {
        scope.launch(Dispatchers.Default) {
            mutex.withLock {
                val next = AccessPassword.generateTemporary(crypto::randomBytes)
                val bytes = AccessPassword.normalizeTemporary(next).encodeToByteArray()
                val record =
                    try {
                        Spake2Plus.register(crypto, bytes)
                    } finally {
                        bytes.fill(0)
                    }
                val previous = verifier.value
                verifier.value = record
                mutablePassword.value = next
                previous?.destroy()
            }
        }
    }

    fun close() {
        verifier.value?.destroy()
        verifier.value = null
        mutablePassword.value = null
    }
}

/** 等待本机用户在确认窗口里作答的连接请求（docs/01 §8.4）。 */
internal class PendingApproval(
    val request: ApprovalRequest,
    private val answer: CompletableDeferred<Approval?>,
) {
    /** [trustDevice]：信任对方，以后免密连接（docs/03 §6.4）。 */
    fun accept(
        permissions: Set<SessionPermission>,
        trustDevice: Boolean,
    ) {
        answer.complete(Approval(permissions, trustDevice))
    }

    fun decline() {
        answer.complete(null)
    }
}

/** 把握手里的确认请求转给界面：握手超时取消等待时，窗口随之关闭。 */
internal class ApprovalBridge : ApprovalPrompt {
    private val mutablePending = MutableStateFlow<PendingApproval?>(null)

    val pending: StateFlow<PendingApproval?> = mutablePending.asStateFlow()

    override suspend fun requestApproval(request: ApprovalRequest): Approval? {
        val answer = CompletableDeferred<Approval?>()
        val pending = PendingApproval(request, answer)
        mutablePending.value = pending
        try {
            return answer.await()
        } finally {
            mutablePending.compareAndSet(pending, null)
        }
    }
}

/** 宿主取不到计算机名时发给对方显示的本机名称（还没有“设备名称”设置）。 */
internal fun DevicePlatform.defaultDeviceName(): String =
    when (this) {
        DevicePlatform.ANDROID -> "Android"
        DevicePlatform.IOS -> "iOS"
        DevicePlatform.HARMONY_OS -> "HarmonyOS"
        DevicePlatform.WINDOWS -> "Windows"
        DevicePlatform.MACOS -> "macOS"
        DevicePlatform.WEB -> "Web"
        DevicePlatform.LINUX -> "Linux"
    }
