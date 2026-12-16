package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.Argon2Params
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityProof
import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.Spake2PlusProver
import com.go.rc.core.crypto.Spake2PlusResult
import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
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
 * 主控端（SPAKE2+ 证明方）的握手（docs/03 §6.1）：
 *
 * ```
 * connect → pake-params → pake-share → pake-reply（校验 confirmV）→ pake-confirm
 * → sealed identity-proof ⇄ identity-proof → 等待 accepted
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
     * 向 [target] 发起连接。[targetPublicKey] 是信令服务器 `presence` 给出的对方身份公钥（32 字节）：
     * SPAKE2+ 需要先知道 idVerifier；服务器给了假公钥也只会让确认失败（docs/03 §6.2）。
     *
     * 取消调用（用户放弃连接）时会通知对方并清理。
     */
    suspend fun connect(
        target: DeviceId,
        targetPublicKey: ByteArray,
        password: String,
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
            log.i { "向 $target 发起连接（会话 ${Redact.sessionId(sessionId)}）" }
            val outcome = run(attempt, sessionIdBytes, targetPublicKey, password, requested.withView(), onStage)
            if (outcome is HandshakeOutcome.Established) session = outcome.session
            if (outcome is HandshakeOutcome.Failed) log.i { "连接 $target 失败：${outcome.reason} ${outcome.rejectReason ?: ""}" }
            return outcome
        } catch (e: CancellationException) {
            // 用户放弃：通知对方关闭确认窗口。
            withContext(NonCancellable) { channel.send(PeerMessage.Reject(sessionId, RejectReason.USER_DECLINED)) }
            throw e
        } finally {
            // 成功时 Sealed 通道已交给会话（attempt.sealed 为 null），这里只清零 SPAKE2+ 的中间秘密。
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
        password: String,
        requested: Set<SessionPermission>,
        onStage: (HandshakeStage) -> Unit,
    ): HandshakeOutcome {
        val channel = attempt.channel
        val sessionId = attempt.sessionId
        val myPublicKey = local.identity.publicKey()
        val me = PeerIdentity(local.deviceId(), Base64Url.encode(myPublicKey), local.name, local.platform)
        if (!channel.send(PeerMessage.Connect(sessionId, ProtocolVersion.CURRENT, me, AuthMethod.PASSWORD, requested))) {
            return HandshakeOutcome.Failed(CloseReason.NETWORK_FAILED)
        }

        val params =
            when (val reply = channel.receive(timeouts.stepMillis)) {
                null -> return attempt.abort(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                is PeerMessage.Reject -> return reply.toOutcome()
                is PeerMessage.PakeParams -> reply
                else -> return attempt.abort(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
            }
        val argon2 = Argon2Params(params.kdf.memoryKiB, params.kdf.iterations, params.kdf.parallelism)
        val salt = Base64Url.decode(params.salt)
        if (params.kdf.algorithm != Argon2Params.ALGORITHM || !argon2.isAcceptable || salt == null || salt.size < MIN_SALT_SIZE) {
            log.w { "对方给出的口令派生参数不可接受" }
            return attempt.abort(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
        }

        // Argon2id 占用约 19 MiB、耗时数十毫秒，放到后台线程。
        val prover =
            withContext(Dispatchers.Default) {
                val passwordBytes = AccessPassword.normalizeTemporary(password).encodeToByteArray()
                try {
                    val secrets = Spake2Plus.deriveProverSecrets(crypto, passwordBytes, salt, argon2)
                    Spake2PlusProver.start(crypto, Spake2Plus.context(sessionIdBytes), myPublicKey, targetPublicKey, secrets)
                } finally {
                    passwordBytes.fill(0)
                }
            }
        attempt.prover = prover
        if (!channel.send(PeerMessage.PakeShare(sessionId, Base64Url.encode(prover.shareP)))) {
            return HandshakeOutcome.Failed(CloseReason.NETWORK_FAILED)
        }

        val pakeReply =
            when (val reply = channel.receive(timeouts.stepMillis)) {
                null -> return attempt.abort(CloseReason.TIMEOUT, RejectReason.TIMEOUT)
                is PeerMessage.Reject -> return reply.toOutcome()
                is PeerMessage.PakeReply -> reply
                else -> return attempt.abort(CloseReason.PROTOCOL_ERROR, RejectReason.NOT_ALLOWED)
            }
        val claimedKey = Base64Url.decode(pakeReply.controlled.publicKey)
        if (claimedKey == null || !claimedKey.contentEquals(targetPublicKey)) {
            // 回复里的身份与服务器登记的不一致：可能是中间人，不再继续。
            log.w { "对方在 pake-reply 中声明的身份公钥与服务器登记的不一致" }
            return attempt.abort(CloseReason.SECURITY_VIOLATION, RejectReason.NOT_ALLOWED)
        }
        val shareV = Base64Url.decode(pakeReply.shareV)
        val confirmV = Base64Url.decode(pakeReply.confirmV)
        val finish =
            if (shareV != null && confirmV != null) prover.finish(shareV, confirmV) else null
        if (finish == null) {
            // 口令错误（或被篡改，两者无法区分）：告诉对方，不再发 pake-confirm。
            channel.send(PeerMessage.Reject(sessionId, RejectReason.BAD_PASSWORD))
            return HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.BAD_PASSWORD)
        }
        val result = finish.result
        attempt.result = result
        if (!channel.send(PeerMessage.PakeConfirm(sessionId, Base64Url.encode(finish.confirmP)))) {
            return HandshakeOutcome.Failed(CloseReason.NETWORK_FAILED)
        }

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
                deviceId = channel.peer,
                publicKey = targetPublicKey.copyOf(),
                name = pakeReply.controlled.name,
                platform = pakeReply.controlled.platform,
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
        return HandshakeOutcome.Established(session)
    }

    private fun PeerMessage.Reject.toOutcome(): HandshakeOutcome.Failed =
        HandshakeOutcome.Failed(CloseReason.REJECTED, reason, retryAfterSeconds)

    /** 一次连接尝试中需要在失败时清理的状态。 */
    private class Attempt(
        val channel: PeerChannel,
        val sessionId: String,
    ) {
        var prover: Spake2PlusProver? = null
        var result: Spake2PlusResult? = null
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
            result?.destroy()
            sealed?.destroy()
        }
    }

    private companion object {
        const val PUBLIC_KEY_SIZE = 32
        const val MIN_SALT_SIZE = 8
    }
}

/** 查看屏幕是任何会话的必选权限（docs/03 §8）。 */
internal fun Set<SessionPermission>.withView(): Set<SessionPermission> = this + SessionPermission.VIEW_SCREEN
