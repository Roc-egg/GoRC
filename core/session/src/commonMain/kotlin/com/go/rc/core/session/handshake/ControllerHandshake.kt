package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.Argon2Params
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityProof
import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.SharedSecrets
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.Spake2PlusProver
import com.go.rc.core.crypto.TrustKeyExchange
import com.go.rc.core.crypto.TrustRole
import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.filesOnly
import com.go.rc.core.protocol.AuthMethod
import com.go.rc.core.protocol.PeerIdentity
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.session.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 主控端的握手（docs/03 §6.1）：口令认证时是 SPAKE2+ 证明方，被对方信任过的设备用身份密钥免密认证（docs/03 §6.4）。
 *
 * ```
 * 口令：connect → pake-params → pake-share → pake-reply（校验 confirmV）→ pake-confirm
 * 免密：connect → trust-reply（验签）→ trust-confirm
 * 之后：sealed identity-proof ⇄ identity-proof → 等待 accepted
 * ```
 *
 * 任何一步失败或超时都发 `reject` 并中止。成功后返回 [SecureSession]，SDP 与 ICE 候选由调用方经它交换。
 */
class ControllerHandshake(
    private val hub: PeerHub,
    private val crypto: CryptoProvider,
    private val local: LocalDevice,
    private val scope: CoroutineScope,
    private val timeouts: HandshakeTimeouts = HandshakeTimeouts(),
) {
    private val log = Logger("handshake")

    /**
     * 向 [target] 发起连接。[targetPublicKey] 是信令服务器 `presence`（或局域网 `lan-hello`）给出的对方身份公钥（32 字节）：
     * SPAKE2+ 需要先知道 idVerifier；给了假公钥也只会让确认失败（docs/03 §6.2、§10）。
     *
     * [password] 为 null 表示以信任设备的身份免密连接，此时 [targetPublicKey] 必须是本机保存的那个公钥：对方据此证明自己。
     *
     * 取消调用（用户放弃连接）时会通知对方并清理。
     */
    suspend fun connect(
        target: PeerAddress,
        targetPublicKey: ByteArray,
        password: String?,
        requested: Set<SessionPermission>,
        onStage: (HandshakeStage) -> Unit = {},
    ): HandshakeOutcome {
        require(targetPublicKey.size == PUBLIC_KEY_SIZE) { "对方身份公钥应为 $PUBLIC_KEY_SIZE 字节" }
        val sessionIdBytes = crypto.randomBytes(Spake2Plus.SESSION_ID_SIZE)
        val sessionId = Base64Url.encode(sessionIdBytes)
        val channel = hub.open(target, sessionId)
        val attempt = Attempt(channel, sessionId)
        var session: SecureSession? = null
        try {
            onStage(HandshakeStage.AUTHENTICATING)
            log.i { "向 $target 发起连接（会话 ${Redact.sessionId(sessionId)}${if (password == null) "，免密" else ""}）" }
            val outcome = run(attempt, sessionIdBytes, targetPublicKey, password, requested.withView(), onStage)
            if (outcome is HandshakeOutcome.Established) session = outcome.session
            if (outcome is HandshakeOutcome.Failed) log.i { "连接 $target 失败：${outcome.reason} ${outcome.rejectReason ?: ""}" }
            return outcome
        } catch (e: CancellationException) {
            // 用户放弃：通知对方关闭确认窗口。
            withContext(NonCancellable) { channel.send(PeerMessage.Reject(sessionId, RejectReason.USER_DECLINED)) }
            throw e
        } finally {
            // 成功时 Sealed 通道已交给会话（attempt.sealed 为 null），这里只清零认证的中间秘密。
            withContext(NonCancellable) {
                attempt.destroy()
                if (session == null) channel.close()
            }
        }
    }

    private suspend fun run(
        attempt: Attempt,
        sessionIdBytes: ByteArray,
        targetPublicKey: ByteArray,
        password: String?,
        requested: Set<SessionPermission>,
        onStage: (HandshakeStage) -> Unit,
    ): HandshakeOutcome {
        val channel = attempt.channel
        val sessionId = attempt.sessionId
        val myPublicKey = local.identity.publicKey()
        val authentication =
            if (password != null) {
                authenticateWithPassword(attempt, sessionIdBytes, myPublicKey, targetPublicKey, password, requested)
            } else {
                authenticateAsTrusted(attempt, sessionIdBytes, myPublicKey, targetPublicKey, requested)
            }
        val controlled =
            when (authentication) {
                is Authentication.Passed -> authentication.controlled
                is Authentication.Failed -> return authentication.outcome
            }
        val result = checkNotNull(attempt.result)

        val sealed = SealedChannel.forController(crypto, result.sharedKey, sessionIdBytes)
        attempt.sealed = sealed
        val sealedIo = SealedIo(channel, sealed, sessionId)
        // 认证后的第一条 Sealed 必须是 identity-proof（docs/03 §6.3）。
        val proof = IdentityProof.sign(local.identity, result.transcriptHash)
        if (!sealedIo.send(SealedBody.IdentityProof(Base64Url.encode(proof)))) return HandshakeOutcome.Failed(CloseReason.NETWORK_FAILED)
        val peerProof =
            when (val received = sealedIo.receive(timeouts.stepMillis)) {
                is SealedIo.Received.Body -> received.body as? SealedBody.IdentityProof
                is SealedIo.Received.Rejected -> return received.message.toOutcome()
                SealedIo.Received.Timeout -> return attempt.abort(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                SealedIo.Received.Invalid -> null
            }
        val signature = peerProof?.let { Base64Url.decode(it.signature) }
        if (signature == null || !IdentityProof.verify(crypto, targetPublicKey, result.transcriptHash, signature)) {
            log.w { "对方的 identity-proof 无效，按安全违规中止" }
            return attempt.abort(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
        }

        onStage(HandshakeStage.AWAITING_APPROVAL)
        val accepted =
            when (val received = sealedIo.receive(timeouts.awaitApprovalMillis)) {
                is SealedIo.Received.Body -> {
                    received.body as? SealedBody.Accepted
                        ?: return attempt.abort(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
                }

                is SealedIo.Received.Rejected -> {
                    return received.message.toOutcome()
                }

                SealedIo.Received.Timeout -> {
                    return attempt.abort(CloseReason.REJECTED, RejectReason.TIMEOUT)
                }

                SealedIo.Received.Invalid -> {
                    return attempt.abort(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
                }
            }
        val peer =
            VerifiedPeer(
                address = channel.peer,
                publicKey = targetPublicKey.copyOf(),
                name = controlled.name,
                platform = controlled.platform,
            )
        val session =
            SecureSession(
                sessionId = sessionId,
                role = SessionRole.CONTROLLER,
                peer = peer,
                granted = accepted.granted,
                safetyNumber = safetyNumber(crypto, myPublicKey, targetPublicKey),
                channel = channel,
                sealed = sealed,
                scope = scope,
            )
        attempt.sealed = null
        log.i { "与 ${channel.peer} 的加密会话已建立（会话 ${Redact.sessionId(sessionId)}）" }
        return HandshakeOutcome.Established(session, accepted.trusted)
    }

    /** 口令认证（docs/03 §6.2）；成功后共有秘密放在 [Attempt.result]。 */
    private suspend fun authenticateWithPassword(
        attempt: Attempt,
        sessionIdBytes: ByteArray,
        myPublicKey: ByteArray,
        targetPublicKey: ByteArray,
        password: String,
        requested: Set<SessionPermission>,
    ): Authentication {
        val channel = attempt.channel
        val sessionId = attempt.sessionId
        val connect =
            PeerMessage.Connect(
                sessionId,
                ProtocolVersion.CURRENT,
                me(myPublicKey),
                AuthMethod.PASSWORD,
                requested,
                permanent = !AccessPassword.isTemporary(password),
            )
        if (!channel.send(connect)) return networkFailed()

        val params =
            when (val reply = channel.receive(timeouts.stepMillis)) {
                null -> return attempt.fail(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                is PeerMessage.Reject -> return Authentication.Failed(reply.toOutcome())
                is PeerMessage.PakeParams -> reply
                else -> return attempt.fail(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
            }
        val argon2 = Argon2Params(params.kdf.memoryKiB, params.kdf.iterations, params.kdf.parallelism)
        val salt = Base64Url.decode(params.salt)
        if (params.kdf.algorithm != Argon2Params.ALGORITHM || !argon2.isAcceptable || salt == null || salt.size < MIN_SALT_SIZE) {
            log.w { "对方给出的口令派生参数不可接受" }
            return attempt.fail(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
        }

        // Argon2id 占用约 19 MiB、耗时数十毫秒，放到后台线程。
        val prover =
            withContext(Dispatchers.Default) {
                val passwordBytes = AccessPassword.toBytes(password)
                try {
                    val secrets = Spake2Plus.deriveProverSecrets(crypto, passwordBytes, salt, argon2)
                    Spake2PlusProver.start(crypto, Spake2Plus.context(sessionIdBytes), myPublicKey, targetPublicKey, secrets)
                } finally {
                    passwordBytes.fill(0)
                }
            }
        attempt.prover = prover
        if (!channel.send(PeerMessage.PakeShare(sessionId, Base64Url.encode(prover.shareP)))) return networkFailed()

        val pakeReply =
            when (val reply = channel.receive(timeouts.stepMillis)) {
                null -> return attempt.fail(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                is PeerMessage.Reject -> return Authentication.Failed(reply.toOutcome())
                is PeerMessage.PakeReply -> reply
                else -> return attempt.fail(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
            }
        if (!pakeReply.controlled.claims(targetPublicKey)) return attempt.fail(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
        val shareV = Base64Url.decode(pakeReply.shareV)
        val confirmV = Base64Url.decode(pakeReply.confirmV)
        val finish =
            if (shareV != null && confirmV != null) prover.finish(shareV, confirmV) else null
        if (finish == null) {
            // 口令错误（或被篡改，两者无法区分）：告诉对方，不再发 pake-confirm。
            return attempt.fail(CloseReason.REJECTED, RejectReason.BAD_PASSWORD)
        }
        attempt.result = finish.result
        if (!channel.send(PeerMessage.PakeConfirm(sessionId, Base64Url.encode(finish.confirmP)))) return networkFailed()
        return Authentication.Passed(pakeReply.controlled)
    }

    /** 以信任设备的身份免密认证（docs/03 §6.4）：先用保存的公钥验证对方，再出示自己的签名。 */
    private suspend fun authenticateAsTrusted(
        attempt: Attempt,
        sessionIdBytes: ByteArray,
        myPublicKey: ByteArray,
        targetPublicKey: ByteArray,
        requested: Set<SessionPermission>,
    ): Authentication {
        val channel = attempt.channel
        val sessionId = attempt.sessionId
        val exchange = TrustKeyExchange.start(crypto, TrustRole.CONTROLLER, sessionIdBytes, myPublicKey, targetPublicKey)
        attempt.exchange = exchange
        val connect =
            PeerMessage.Connect(
                sessionId,
                ProtocolVersion.CURRENT,
                me(myPublicKey),
                AuthMethod.TRUSTED_DEVICE,
                requested,
                ephemeral = Base64Url.encode(exchange.ephemeral),
            )
        if (!channel.send(connect)) return networkFailed()

        val reply =
            when (val message = channel.receive(timeouts.stepMillis)) {
                null -> return attempt.fail(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                is PeerMessage.Reject -> return Authentication.Failed(message.toOutcome())
                is PeerMessage.TrustReply -> message
                else -> return attempt.fail(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
            }
        if (!reply.controlled.claims(targetPublicKey)) return attempt.fail(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
        val secrets = Base64Url.decode(reply.ephemeral)?.let(exchange::agree)
        attempt.result = secrets
        val signature = Base64Url.decode(reply.signature)
        if (secrets == null || signature == null || !exchange.verifyPeer(secrets, signature)) {
            log.w { "对方无法证明自己是保存过的那台设备，按安全违规中止" }
            return attempt.fail(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
        }
        val mine = Base64Url.encode(exchange.sign(local.identity, secrets))
        if (!channel.send(PeerMessage.TrustConfirm(sessionId, mine))) return networkFailed()
        return Authentication.Passed(reply.controlled)
    }

    private fun me(myPublicKey: ByteArray) = PeerIdentity(local.deviceId(), Base64Url.encode(myPublicKey), local.name, local.platform)

    /** 回复里声明的身份与服务器登记（或 lan-hello 声明、本机保存）的不一致：可能是中间人，不能继续。 */
    private fun PeerIdentity.claims(expected: ByteArray): Boolean {
        val same = Base64Url.decode(publicKey)?.contentEquals(expected) == true
        if (!same) log.w { "对方在握手中声明的身份公钥与之前给出的不一致" }
        return same
    }

    private fun networkFailed() = Authentication.Failed(HandshakeOutcome.Failed(CloseReason.NETWORK_FAILED))

    private suspend fun Attempt.fail(
        reason: CloseReason,
        reject: RejectReason,
    ) = Authentication.Failed(abort(reason, reject))

    /** 认证这一步的结果；之后的 identity-proof 与等待确认对两种认证方式相同。 */
    private sealed interface Authentication {
        class Passed(
            val controlled: PeerIdentity,
        ) : Authentication

        class Failed(
            val outcome: HandshakeOutcome.Failed,
        ) : Authentication
    }

    private fun PeerMessage.Reject.toOutcome(): HandshakeOutcome.Failed =
        HandshakeOutcome.Failed(CloseReason.REJECTED, reason, retryAfterSeconds, movedTo)

    /** 一次连接尝试中需要在失败时清理的状态。 */
    private class Attempt(
        val channel: PeerChannel,
        val sessionId: String,
    ) {
        var prover: Spake2PlusProver? = null
        var exchange: TrustKeyExchange? = null
        var result: SharedSecrets? = null
        var sealed: SealedChannel? = null

        /** 通知对方后以 [reason] 结束。 */
        suspend fun abort(
            reason: CloseReason,
            reject: RejectReason,
        ): HandshakeOutcome.Failed {
            channel.send(PeerMessage.Reject(sessionId, reject))
            return HandshakeOutcome.Failed(reason, if (reason == CloseReason.REJECTED) reject else null)
        }

        fun destroy() {
            prover?.destroy()
            exchange?.destroy()
            result?.destroy()
            sealed?.destroy()
        }
    }

    private companion object {
        const val PUBLIC_KEY_SIZE = 32
        const val MIN_SALT_SIZE = 8
    }
}

/** 查看屏幕是必选权限，除了只传文件的会话；那种会话也不能夹带别的权限（docs/03 §8）。 */
internal fun Set<SessionPermission>.withView(): Set<SessionPermission> =
    if (filesOnly) SessionPermission.FILES_ONLY else this + SessionPermission.VIEW_SCREEN
