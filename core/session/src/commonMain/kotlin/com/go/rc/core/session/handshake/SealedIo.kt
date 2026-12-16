package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.SafetyNumber
import com.go.rc.core.crypto.SealedChannel
import com.go.rc.core.crypto.SealedChannelException
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.SealedBody
import kotlinx.serialization.SerializationException

/** 握手阶段（会话对象建立前）的 Sealed 收发：identity-proof 与 accepted。 */
internal class SealedIo(
    private val channel: PeerChannel,
    private val sealed: SealedChannel,
    private val sessionId: String,
) {
    sealed interface Received {
        class Body(
            val body: SealedBody,
        ) : Received

        /** 对方发来明文 reject（例如用户拒绝、确认超时）。 */
        class Rejected(
            val message: PeerMessage.Reject,
        ) : Received

        data object Timeout : Received

        /** 解密失败、重放、无法解析或收到不该出现的明文消息：按安全违规处理。 */
        data object Invalid : Received
    }

    suspend fun send(body: SealedBody): Boolean {
        val frame = sealed.seal(ProtocolJson.encodeToString(SealedBody.serializer(), body).encodeToByteArray())
        return channel.send(PeerMessage.Sealed(sessionId, frame.seq, Base64Url.encode(frame.ciphertext)))
    }

    suspend fun receive(timeoutMillis: Long): Received =
        when (val message = channel.receive(timeoutMillis)) {
            null -> Received.Timeout
            is PeerMessage.Reject -> Received.Rejected(message)
            is PeerMessage.Sealed -> open(message)
            else -> Received.Invalid
        }

    private fun open(message: PeerMessage.Sealed): Received {
        val ciphertext = Base64Url.decode(message.ciphertext) ?: return Received.Invalid
        val plaintext =
            try {
                sealed.open(message.seq, ciphertext)
            } catch (_: SealedChannelException) {
                return Received.Invalid
            }
        return try {
            Received.Body(ProtocolJson.decodeFromString(SealedBody.serializer(), plaintext.decodeToString()))
        } catch (_: SerializationException) {
            Received.Invalid
        } catch (_: IllegalArgumentException) {
            Received.Invalid
        } finally {
            plaintext.fill(0)
        }
    }
}

/** 双方身份公钥的安全码（docs/03 §6.5）。 */
internal fun safetyNumber(
    crypto: CryptoProvider,
    publicKeyA: ByteArray,
    publicKeyB: ByteArray,
): String = SafetyNumber.format(crypto.sha256(SafetyNumber.transcript(publicKeyA, publicKeyB)))
