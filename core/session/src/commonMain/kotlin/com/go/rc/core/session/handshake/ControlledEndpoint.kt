package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.Argon2Params
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityProof
import com.go.rc.core.crypto.LockoutTracker
import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.SharedSecrets
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.Spake2PlusVerifier
import com.go.rc.core.crypto.TrustKeyExchange
import com.go.rc.core.crypto.TrustRole
import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.model.filesOnly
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
import kotlinx.coroutines.delay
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
 * 被控端：接收连接请求并完成握手（docs/03 §6.1），同一时间只服务一个主控端（docs/03 §8，其余回 busy）。口令认证时是
 * SPAKE2+ 验证方，信任的设备用身份密钥免密认证（docs/03 §6.4）。
 *
 * - 口令验证值由 [passwordVerifier] 提供（当前临时密码，只在内存）；没有时回 `not_allowed`。
 * - 固定密码的由 [permanentVerifier] 提供（ADR-046）：用它连上不弹确认窗口；没有设时按密码错误处理。
 * - 按主控端身份公钥计失败次数并锁定（[LockoutTracker]）：发出 pake-reply 即记一次失败，确认成功才清零。
 *   这样对方拿到 confirmV 后自行判断口令对错、却不发 pake-confirm 的猜测方式同样会被计数。
 * - 认证与 identity-proof 都通过后才调用 [approval] 弹出确认窗口，避免陌生人用错误密码骚扰用户。用户关闭了“被控时需要我确认”
 *   （[skipApproval]）时不弹，通过认证就接受（docs/03 §8）。
 */
class ControlledEndpoint(
    private val hub: PeerHub,
    private val crypto: CryptoProvider,
    private val local: LocalDevice,
    private val scope: CoroutineScope,
    private val passwordVerifier: () -> PasswordVerifier?,
    private val permanentVerifier: () -> PasswordVerifier? = { null },
    private val approval: ApprovalPrompt,
    /** 信任的主控端（docs/03 §6.4）；为 null 时不提供信任设备，只接受口令连接。 */
    private val trust: TrustedControllers? = null,
    /** 对这个身份公钥不用再确认：用户关闭了“被控时需要我确认”，或主应用里已经接受过它。每次连接时读取。 */
    private val skipApproval: (ByteArray) -> Boolean = { false },
    /** 本机能读写文件（ADR-041）；不能时对方申请了也不给，确认窗口里不出现这一项。 */
    private val filesSupported: () -> Boolean = { true },
    /**
     * 用户接受后把会话交给另一个进程（iOS 27 以下的广播扩展，ADR-032），返回主控端应当重连的端口（经服务器时为 0）；
     * 没能交出去（用户取消了共享）返回 null。为 null 时会话就在本进程里。
     */
    private val handOver: (suspend (VerifiedPeer, Approval) -> Int?)? = null,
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

    private val mutablePaused = MutableStateFlow(0)

    /** 失败太多，口令认证暂停多少秒（docs/03 §7 全局锁定），从触发的那一刻算起；没有暂停时为 0。触发时应用要更换临时密码。 */
    val passwordPausedSeconds: StateFlow<Int> = mutablePaused.asStateFlow()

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
        var secrets: SharedSecrets? = null
        var sealed: SealedChannel? = null
        var session: SecureSession? = null

        try {
            if (connect.protocol != ProtocolVersion.CURRENT) return channel.refuse(RejectReason.PROTOCOL_UNSUPPORTED)
            val sessionIdBytes =
                Base64Url.decode(sessionId)?.takeIf { it.size == Spake2Plus.SESSION_ID_SIZE }
                    ?: return channel.refuse(RejectReason.NOT_ALLOWED)
            val controllerKey =
                Base64Url.decode(connect.controller.publicKey)?.takeIf { it.size == PUBLIC_KEY_SIZE }
                    ?: return channel.refuse(RejectReason.NOT_ALLOWED)
            val myKey = local.identity.publicKey()
            val me = PeerIdentity(local.deviceId(), Base64Url.encode(myKey), local.name, local.platform)
            val authenticated =
                when (connect.method) {
                    AuthMethod.PASSWORD -> authenticateWithPassword(channel, connect.permanent, sessionIdBytes, controllerKey, myKey, me)
                    AuthMethod.TRUSTED_DEVICE -> authenticateTrusted(channel, connect, sessionIdBytes, controllerKey, myKey, me)
                } ?: return null
            secrets = authenticated

            val channelKeys = SealedChannel.forControlled(crypto, authenticated.sharedKey, sessionIdBytes)
            sealed = channelKeys
            val io = SealedIo(channel, channelKeys, sessionId)
            val proof =
                when (val received = io.receive(timeouts.stepMillis)) {
                    is SealedIo.Received.Body -> received.body as? SealedBody.IdentityProof
                    is SealedIo.Received.Rejected -> return null
                    SealedIo.Received.Timeout -> return channel.refuse(RejectReason.TIMEOUT)
                    SealedIo.Received.Invalid -> null
                }
            val signature = proof?.let { Base64Url.decode(it.signature) }
            if (signature == null || !IdentityProof.verify(crypto, controllerKey, authenticated.transcriptHash, signature)) {
                log.w { "主控端的 identity-proof 无效，按安全违规中止" }
                return channel.refuse(RejectReason.NOT_ALLOWED)
            }
            val myProof = IdentityProof.sign(local.identity, authenticated.transcriptHash)
            if (!io.send(SealedBody.IdentityProof(Base64Url.encode(myProof)))) return null

            // 对方已证明持有这个身份私钥，才能按它查信任关系。免密认证期间用户可能刚取消信任，所以重新查一次。
            val existing = trust?.find(controllerKey)
            if (existing == null && connect.method == AuthMethod.TRUSTED_DEVICE) return channel.refuse(RejectReason.NOT_TRUSTED)
            val supported = connect.requested.withView().filterTo(mutableSetOf()) { it.isSupportedLocally() }
            // 只想传文件，而本机不支持。
            if (supported.isEmpty()) return channel.refuse(RejectReason.NOT_ALLOWED)
            val request =
                ApprovalRequest(
                    sessionId = sessionId,
                    peerName = connect.controller.name,
                    peerPlatform = connect.controller.platform,
                    peer = channel.peer,
                    safetyNumber = safetyNumber(crypto, controllerKey, myKey),
                    requested = supported,
                    canTrust = trust != null && existing == null,
                )
            val byPermanentPassword = connect.method == AuthMethod.PASSWORD && connect.permanent
            val unattended = skipApproval(controllerKey) || byPermanentPassword
            val approval =
                if (unattended) {
                    // 用户当面拒绝过的权限不能因为不弹窗就给出去；也不借此信任对方（docs/03 §6.4、§8）。
                    log.i { "${if (byPermanentPassword) "用固定密码连接" else "“被控时需要我确认”已关闭"}，直接接受 ${channel.peer}" }
                    Approval(supported - existing?.declined.orEmpty())
                } else {
                    when (val decision = awaitDecision(channel, request)) {
                        is Decision.Granted -> decision.approval
                        Decision.Declined -> return channel.refuse(RejectReason.USER_DECLINED)
                        Decision.TimedOut -> return channel.refuse(RejectReason.TIMEOUT)
                        Decision.Withdrawn -> return null
                    }
                }
            val allowed = approval.permissions intersect supported
            // 只传文件时唯一的权限没有给，等于拒绝。
            if (supported.filesOnly && allowed.isEmpty()) return channel.refuse(RejectReason.USER_DECLINED)
            val granted = if (supported.filesOnly) allowed else allowed + SessionPermission.VIEW_SCREEN
            val peer = VerifiedPeer(channel.peer, controllerKey, connect.controller.name, connect.controller.platform)
            val grant =
                when {
                    // 没有问过用户，授权范围保持原样，只更新名称与连接时间。
                    unattended -> existing

                    existing != null -> existing.updated(supported, granted)

                    approval.trustDevice && request.canTrust -> TrustGrant(supported, granted)

                    else -> null
                }
            val trusted = grant != null && rememberTrust(peer, grant, alreadyTrusted = existing != null)
            // 接手的进程只会共享屏幕（ADR-032），传文件留在这里。
            if (handOver != null && !granted.filesOnly) {
                val port = handOver.invoke(peer, Approval(granted)) ?: return channel.refuse(RejectReason.USER_DECLINED)
                channel.send(PeerMessage.Reject(sessionId, RejectReason.BUSY, movedTo = port))
                log.i { "${channel.peer} 的会话交给另一个进程" }
                return null
            }
            if (!io.send(SealedBody.Accepted(granted, trusted))) return null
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
                    requested = supported,
                    confirmed = !unattended,
                )
            session = established
            log.i { "已接受 ${channel.peer} 的连接（会话 ${Redact.sessionId(sessionId)}）" }
            return established
        } finally {
            withContext(NonCancellable) {
                secrets?.destroy()
                if (session == null) {
                    sealed?.destroy()
                    channel.close()
                }
            }
        }
    }

    /** SPAKE2+ 口令认证（docs/03 §6.2）；没有通过时已答复对方，返回 null。 */
    private suspend fun authenticateWithPassword(
        channel: PeerChannel,
        permanent: Boolean,
        sessionIdBytes: ByteArray,
        controllerKey: ByteArray,
        myKey: ByteArray,
        me: PeerIdentity,
    ): SharedSecrets? {
        val sessionId = channel.sessionId
        val locked = lockout.remainingLockSeconds(controllerKey)
        if (locked > 0) return channel.refuse(RejectReason.LOCKED_OUT, locked)
        val stored = if (permanent) permanentVerifier() else passwordVerifier()
        if (stored == null && permanent) {
            // 没有设固定密码：多半是临时密码输错了一位。
            lockout.recordFailure(controllerKey)
            countFailure()
            return channel.refuse(RejectReason.BAD_PASSWORD)
        }
        val record = stored?.copy() ?: return channel.refuse(RejectReason.NOT_ALLOWED)
        var verifier: Spake2PlusVerifier? = null
        // 对方拿到 confirmV 就能判断这次猜得对不对，之后没有确认成功的都算失败。
        var guessed = false
        try {
            val kdf =
                KdfParams(
                    algorithm = Argon2Params.ALGORITHM,
                    memoryKiB = record.params.memoryKiB,
                    iterations = record.params.iterations,
                    parallelism = record.params.parallelism,
                )
            if (!channel.send(PeerMessage.PakeParams(sessionId, Base64Url.encode(record.salt), kdf))) return null
            val share =
                when (val message = channel.receive(timeouts.stepMillis)) {
                    null -> return channel.refuse(RejectReason.TIMEOUT)
                    is PeerMessage.Reject -> return null
                    is PeerMessage.PakeShare -> message
                    else -> return channel.refuse(RejectReason.NOT_ALLOWED)
                }
            val shareP = Base64Url.decode(share.shareP) ?: return channel.refuse(RejectReason.NOT_ALLOWED)
            val spake = Spake2PlusVerifier.start(crypto, Spake2Plus.context(sessionIdBytes), controllerKey, myKey, record)
            verifier = spake
            val reply = spake.respond(shareP) ?: return channel.refuse(RejectReason.NOT_ALLOWED)
            lockout.recordFailure(controllerKey)
            guessed = true
            val pakeReply = PeerMessage.PakeReply(sessionId, me, Base64Url.encode(reply.shareV), Base64Url.encode(reply.confirmV))
            if (!channel.send(pakeReply)) return null

            val confirm =
                when (val message = channel.receive(timeouts.stepMillis)) {
                    null -> return channel.refuse(RejectReason.TIMEOUT)
                    is PeerMessage.Reject -> return null
                    is PeerMessage.PakeConfirm -> message
                    else -> return channel.refuse(RejectReason.NOT_ALLOWED)
                }
            val confirmP = Base64Url.decode(confirm.confirmP) ?: return channel.refuse(RejectReason.BAD_PASSWORD)
            val secrets = spake.finish(confirmP) ?: return channel.refuse(RejectReason.BAD_PASSWORD)
            lockout.recordSuccess(controllerKey)
            guessed = false
            return secrets
        } finally {
            if (guessed) countFailure()
            verifier?.destroy()
            record.destroy()
        }
    }

    /** 计入全局锁定（docs/03 §7）。 */
    private fun countFailure() {
        if (!lockout.recordGlobalFailure()) return
        val seconds = lockout.remainingPauseSeconds()
        log.w { "密码输错的次数太多，暂停用密码连接 $seconds 秒" }
        mutablePaused.value = seconds
        scope.launch {
            delay(seconds * 1000L)
            mutablePaused.value = 0
        }
    }

    /**
     * 信任设备的免密认证（docs/03 §6.4）；没有通过时已答复对方，返回 null。不涉及口令，所以不看也不计口令失败次数。
     */
    private suspend fun authenticateTrusted(
        channel: PeerChannel,
        connect: PeerMessage.Connect,
        sessionIdBytes: ByteArray,
        controllerKey: ByteArray,
        myKey: ByteArray,
        me: PeerIdentity,
    ): SharedSecrets? {
        if (trust?.find(controllerKey) == null) return channel.refuse(RejectReason.NOT_TRUSTED)
        val exchange = TrustKeyExchange.start(crypto, TrustRole.CONTROLLED, sessionIdBytes, controllerKey, myKey)
        var secrets: SharedSecrets? = null
        var verified = false
        try {
            val agreed =
                connect.ephemeral?.let(Base64Url::decode)?.let(exchange::agree)
                    ?: return channel.refuse(RejectReason.NOT_ALLOWED)
            secrets = agreed
            val signature = Base64Url.encode(exchange.sign(local.identity, agreed))
            val reply = PeerMessage.TrustReply(channel.sessionId, me, Base64Url.encode(exchange.ephemeral), signature)
            if (!channel.send(reply)) return null
            val confirm =
                when (val message = channel.receive(timeouts.stepMillis)) {
                    null -> return channel.refuse(RejectReason.TIMEOUT)
                    is PeerMessage.Reject -> return null
                    is PeerMessage.TrustConfirm -> message
                    else -> return channel.refuse(RejectReason.NOT_ALLOWED)
                }
            val theirs = Base64Url.decode(confirm.signature)
            if (theirs == null || !exchange.verifyPeer(agreed, theirs)) {
                log.w { "${channel.peer} 冒用信任设备的身份公钥，拒绝" }
                return channel.refuse(RejectReason.NOT_ALLOWED)
            }
            verified = true
            return agreed
        } finally {
            exchange.destroy()
            if (!verified) secrets?.destroy()
        }
    }

    /**
     * 保存信任关系，返回要告诉主控端的结果。已经信任的设备每次都更新：名称可能变了，确认窗口里也可能改了授权。新信任的设备
     * 没能写入存储时不能告诉对方已被信任，否则它下次免密连接会被拒绝；[alreadyTrusted] 的设备更新失败时旧记录还在，仍算信任。
     */
    private suspend fun rememberTrust(
        peer: VerifiedPeer,
        grant: TrustGrant,
        alreadyTrusted: Boolean,
    ): Boolean = trust?.remember(peer, grant) == true || alreadyTrusted

    /** 答复拒绝原因；返回 null 便于在握手步骤里直接 `return`。 */
    private suspend fun PeerChannel.refuse(
        reason: RejectReason,
        retryAfterSeconds: Int? = null,
    ): Nothing? {
        send(PeerMessage.Reject(sessionId, reason, retryAfterSeconds))
        log.i { "拒绝 $peer 的连接（会话 ${Redact.sessionId(sessionId)}）：$reason" }
        return null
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
                        answer.approval == null -> Decision.Declined
                        else -> Decision.Granted(answer.approval)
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

            SessionPermission.FILE_TRANSFER -> filesSupported()

            SessionPermission.AUDIO -> local.platform.capabilities.canShareAudio

            else -> true
        }

    /** 区分“用户拒绝（null）”与“超时”：withTimeoutOrNull 的 null 只表示超时。 */
    private class Answer(
        val approval: Approval?,
    )

    private sealed interface Decision {
        class Granted(
            val approval: Approval,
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
