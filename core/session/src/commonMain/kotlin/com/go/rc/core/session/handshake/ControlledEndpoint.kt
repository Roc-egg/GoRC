package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.Argon2Params
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityProof
import com.go.rc.core.crypto.LockoutTracker
import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.Spake2PlusResult
import com.go.rc.core.crypto.Spake2PlusVerifier
import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.protocol.AuthMethod
import com.go.rc.core.protocol.KdfParams
import com.go.rc.core.protocol.PeerIdentity
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.session.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 被控端（SPAKE2+ 验证方）：接收连接请求并完成握手（docs/03 §6.1），同一时间只服务一个主控端（docs/03 §8，其余回 busy）。
 *
 * - 口令验证值由 [passwordVerifier] 提供（当前临时密码，只在内存）；没有时回 `not_allowed`。
 * - 按主控端身份公钥计失败次数并锁定（[LockoutTracker]）：发出 pake-reply 即记一次失败，确认成功才清零。
 *   这样对方拿到 confirmV 后自行判断口令对错、却不发 pake-confirm 的猜测方式同样会被计数。
 * - 认证与 identity-proof 都通过后才调用 [approval] 弹出确认窗口，避免陌生人用错误密码骚扰用户。
 */
class ControlledEndpoint(
    private val hub: PeerHub,
    private val crypto: CryptoProvider,
    private val local: LocalDevice,
    private val scope: CoroutineScope,
    private val passwordVerifier: () -> PasswordVerifier?,
    private val approval: ApprovalPrompt,
    private val lockout: LockoutTracker = LockoutTracker(),
    private val timeouts: HandshakeTimeouts = HandshakeTimeouts(),
) {
    private val log = Logger("handshake")
    private val mutex = Mutex()
    private var busy = false

    private val mutableActive = MutableStateFlow<SecureSession?>(null)

    /** 正在进行的被控会话（被控浮条据此显示）；没有时为 null。 */
    val activeSession: StateFlow<SecureSession?> = mutableActive.asStateFlow()

    private val mutableEnded = MutableSharedFlow<CloseReason>(extraBufferCapacity = 4)

    /** 被控会话结束（原因）；应用据此更换临时密码（docs/03 §7）。 */
    val sessionEnded: SharedFlow<CloseReason> = mutableEnded.asSharedFlow()

    /** 开始接受连接请求。 */
    suspend fun start() {
        hub.setConnectHandler { incoming -> onConnect(incoming) }
    }

    /** 不再接受新的连接请求（已建立的会话不受影响）。 */
    suspend fun stop() {
        hub.setConnectHandler(null)
    }

    private suspend fun onConnect(incoming: IncomingConnect) {
        val accepted =
            mutex.withLock {
                if (busy) {
                    false
                } else {
                    busy = true
                    true
                }
            }
        if (!accepted) {
            incoming.channel.send(PeerMessage.Reject(incoming.connect.sessionId, RejectReason.BUSY))
            incoming.channel.close()
            return
        }
        scope.launch {
            val session =
                try {
                    handshake(incoming)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.w(e) { "被控端握手异常" }
                    incoming.channel.send(PeerMessage.Reject(incoming.connect.sessionId, RejectReason.NOT_ALLOWED))
                    incoming.channel.close()
                    null
                }
            if (session == null) {
                mutex.withLock { busy = false }
                return@launch
            }
            mutableActive.value = session
            val reason = session.ended.first { it != null } ?: CloseReason.LOCAL_HANGUP
            mutableActive.value = null
            mutex.withLock { busy = false }
            mutableEnded.emit(reason)
        }
    }

    private suspend fun handshake(incoming: IncomingConnect): SecureSession? {
        val connect = incoming.connect
        val channel = incoming.channel
        val sessionId = connect.sessionId
        var record: PasswordVerifier? = null
        var verifier: Spake2PlusVerifier? = null
        var result: Spake2PlusResult? = null
        var sealed: SealedChannel? = null
        var session: SecureSession? = null

        suspend fun reject(
            reason: RejectReason,
            retryAfterSeconds: Int? = null,
        ): SecureSession? {
            channel.send(PeerMessage.Reject(sessionId, reason, retryAfterSeconds))
            log.i { "拒绝 ${channel.peer} 的连接（会话 ${Redact.sessionId(sessionId)}）：$reason" }
            return null
        }

        try {
            if (connect.protocol != ProtocolVersion.CURRENT) return reject(RejectReason.PROTOCOL_UNSUPPORTED)
            if (connect.method != AuthMethod.PASSWORD) return reject(RejectReason.NOT_ALLOWED)
            val sessionIdBytes =
                Base64Url.decode(sessionId)?.takeIf { it.size == Spake2Plus.SESSION_ID_SIZE }
                    ?: return reject(RejectReason.NOT_ALLOWED)
            val controllerKey =
                Base64Url.decode(connect.controller.publicKey)?.takeIf { it.size == PUBLIC_KEY_SIZE }
                    ?: return reject(RejectReason.NOT_ALLOWED)
            val locked = lockout.remainingLockSeconds(controllerKey)
            if (locked > 0) return reject(RejectReason.LOCKED_OUT, locked)
            val currentRecord = passwordVerifier()?.copy() ?: return reject(RejectReason.NOT_ALLOWED)
            record = currentRecord
            val myKey = local.identity.publicKey()
            val me = PeerIdentity(local.deviceId(), Base64Url.encode(myKey), local.name, local.platform)

            val kdf =
                KdfParams(
                    algorithm = Argon2Params.ALGORITHM,
                    memoryKiB = currentRecord.params.memoryKiB,
                    iterations = currentRecord.params.iterations,
                    parallelism = currentRecord.params.parallelism,
                )
            if (!channel.send(PeerMessage.PakeParams(sessionId, Base64Url.encode(currentRecord.salt), kdf))) return null
            val share =
                when (val message = channel.receive(timeouts.stepMillis)) {
                    null -> return reject(RejectReason.TIMEOUT)
                    is PeerMessage.Reject -> return null
                    is PeerMessage.PakeShare -> message
                    else -> return reject(RejectReason.NOT_ALLOWED)
                }
            val shareP = Base64Url.decode(share.shareP) ?: return reject(RejectReason.NOT_ALLOWED)
            val spake = Spake2PlusVerifier.start(crypto, Spake2Plus.context(sessionIdBytes), controllerKey, myKey, currentRecord)
            verifier = spake
            val reply = spake.respond(shareP) ?: return reject(RejectReason.NOT_ALLOWED)
            lockout.recordFailure(controllerKey)
            val pakeReply = PeerMessage.PakeReply(sessionId, me, Base64Url.encode(reply.shareV), Base64Url.encode(reply.confirmV))
            if (!channel.send(pakeReply)) return null

            val confirm =
                when (val message = channel.receive(timeouts.stepMillis)) {
                    null -> return reject(RejectReason.TIMEOUT)
                    is PeerMessage.Reject -> return null
                    is PeerMessage.PakeConfirm -> message
                    else -> return reject(RejectReason.NOT_ALLOWED)
                }
            val confirmP = Base64Url.decode(confirm.confirmP) ?: return reject(RejectReason.BAD_PASSWORD)
            val authenticated = spake.finish(confirmP) ?: return reject(RejectReason.BAD_PASSWORD)
            result = authenticated
            lockout.recordSuccess(controllerKey)

            val channelKeys = SealedChannel.forControlled(crypto, authenticated.sharedKey, sessionIdBytes)
            sealed = channelKeys
            val io = SealedIo(channel, channelKeys, sessionId)
            val proof =
                when (val received = io.receive(timeouts.stepMillis)) {
                    is SealedIo.Received.Body -> received.body as? SealedBody.IdentityProof
                    is SealedIo.Received.Rejected -> return null
                    SealedIo.Received.Timeout -> return reject(RejectReason.TIMEOUT)
                    SealedIo.Received.Invalid -> null
                }
            val signature = proof?.let { Base64Url.decode(it.signature) }
            if (signature == null || !IdentityProof.verify(crypto, controllerKey, authenticated.transcriptHash, signature)) {
                log.w { "主控端的 identity-proof 无效，按安全违规中止" }
                return reject(RejectReason.NOT_ALLOWED)
            }
            val myProof = IdentityProof.sign(local.identity, authenticated.transcriptHash)
            if (!io.send(SealedBody.IdentityProof(Base64Url.encode(myProof)))) return null

            val supported = connect.requested.withView().filterTo(mutableSetOf()) { it.isSupportedLocally() }
            val request =
                ApprovalRequest(
                    sessionId = sessionId,
                    peerName = connect.controller.name,
                    peerPlatform = connect.controller.platform,
                    peerDeviceId = channel.peer,
                    safetyNumber = safetyNumber(crypto, controllerKey, myKey),
                    requested = supported,
                )
            val granted =
                when (val decision = awaitDecision(channel, request)) {
                    is Decision.Granted -> (decision.permissions intersect supported) + SessionPermission.VIEW_SCREEN
                    Decision.Declined -> return reject(RejectReason.USER_DECLINED)
                    Decision.TimedOut -> return reject(RejectReason.TIMEOUT)
                    Decision.Withdrawn -> return null
                }
            if (!io.send(SealedBody.Accepted(granted))) return null
            val peer = VerifiedPeer(channel.peer, controllerKey, connect.controller.name, connect.controller.platform)
            val established =
                SecureSession(
                    sessionId = sessionId,
                    role = SessionRole.CONTROLLED,
                    peer = peer,
                    granted = granted,
                    safetyNumber = request.safetyNumber,
                    channel = channel,
                    sealed = channelKeys,
                    scope = scope,
                )
            session = established
            log.i { "已接受 ${channel.peer} 的连接（会话 ${Redact.sessionId(sessionId)}）" }
            return established
        } finally {
            withContext(NonCancellable) {
                verifier?.destroy()
                result?.destroy()
                record?.destroy()
                if (session == null) {
                    sealed?.destroy()
                    channel.close()
                }
            }
        }
    }

    /**
     * 等待本机用户确认；期间主控端放弃（发来 reject 或任何其他消息）时撤回确认窗口。
     */
    private suspend fun awaitDecision(
        channel: PeerChannel,
        request: ApprovalRequest,
    ): Decision =
        coroutineScope {
            val prompt =
                async {
                    val answer = withTimeoutOrNull(timeouts.approvalMillis) { Answer(approval.requestApproval(request)) }
                    when {
                        answer == null -> Decision.TimedOut
                        answer.permissions == null -> Decision.Declined
                        else -> Decision.Granted(answer.permissions)
                    }
                }
            val withdrawn =
                async {
                    channel.receive()
                    Decision.Withdrawn
                }
            val decision =
                select {
                    prompt.onAwait { it }
                    withdrawn.onAwait { it }
                }
            prompt.cancel()
            withdrawn.cancel()
            decision
        }

    private fun SessionPermission.isSupportedLocally(): Boolean =
        when (this) {
            // 平台不支持的权限在 accepted 中自动剔除（docs/03 §8），例如 iOS 被控没有输入注入。
            SessionPermission.CONTROL_INPUT -> local.platform.capabilities.canAcceptInput

            else -> true
        }

    /** 区分“用户拒绝（null）”与“超时”：withTimeoutOrNull 的 null 只表示超时。 */
    private class Answer(
        val permissions: Set<SessionPermission>?,
    )

    private sealed interface Decision {
        class Granted(
            val permissions: Set<SessionPermission>,
        ) : Decision

        data object Declined : Decision

        data object TimedOut : Decision

        /** 主控端在等待期间放弃了连接。 */
        data object Withdrawn : Decision
    }

    private companion object {
        const val PUBLIC_KEY_SIZE = 32
    }
}
