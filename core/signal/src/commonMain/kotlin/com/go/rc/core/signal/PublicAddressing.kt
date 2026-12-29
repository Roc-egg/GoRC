package com.go.rc.core.signal

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.PublicMailbox
import com.go.rc.core.protocol.PublicMessage
import kotlinx.serialization.SerializationException

/** 公共服务器上的一个信箱：往 [topic] 发、用 [key] 加密。知道 [key] 的人能读，也能往里放。 */
internal class Mailbox(
    val topic: String,
    val key: ByteArray,
) {
    fun toMessage(): PublicMailbox = PublicMailbox(topic, Base64Url.encode(key))

    companion object {
        const val KEY_SIZE = 32
        const val TOPIC_SIZE = 16

        /** 对方给的收信地址；格式不对时返回 null。主题只认 16 字节的 base64url，不让对方指使我们往任意主题发消息。 */
        fun of(message: PublicMailbox): Mailbox? {
            val key = Base64Url.decode(message.key)?.takeIf { it.size == KEY_SIZE } ?: return null
            if (Base64Url.decode(message.topic)?.size != TOPIC_SIZE) return null
            return Mailbox(message.topic, key)
        }
    }
}

/** 信封里解出来的消息；[sender] 由签名的公钥算出，别人冒充不了。 */
internal class OpenedEnvelope(
    val sender: DeviceId,
    val publicKey: ByteArray,
    val message: PublicMessage,
)

/**
 * 公共服务器牵线用到的推算与加解密（docs/03 §5.4）。
 *
 * 公共服务器谁都能连、谁都能订阅，所以主题名与内容都不能让它看懂：两者由设备码经 Argon2id 算出，
 * 只有知道设备码的人才找得到、解得开。设备码只有 12 位数字，慢哈希让“把所有号码都算一遍”不划算。
 */
internal class PublicAddressing(
    private val crypto: CryptoProvider,
) {
    /**
     * 由身份公钥算出 12 位设备码：没有服务器来分配，每台设备自己就能得到固定的号码。用满 12 位是因为 9 位只有九千万个，
     * 几万台设备就会撞号。
     */
    fun deviceIdOf(publicKey: ByteArray): DeviceId {
        val digest = crypto.sha256(CODE_CONTEXT.encodeToByteArray() + byteArrayOf(0) + publicKey)
        var number = 0uL
        for (index in 0 until Long.SIZE_BYTES) number = (number shl 8) or (digest[index].toULong() and 0xFFuL)
        // 主体 11 位、首位不为 0：10^10 + [0, 9·10^10)。取模偏差约 5·10^-9，可以忽略。
        return DeviceId.fromBody((FIRST_BODY + number % BODY_COUNT).toString())
    }

    /** [deviceId] 的信箱。阻塞约几十毫秒，不要在界面线程调用。 */
    fun mailboxOf(deviceId: DeviceId): Mailbox {
        val secret =
            crypto.argon2id(
                password = deviceId.value.encodeToByteArray(),
                salt = MAILBOX_SALT.encodeToByteArray(),
                memoryKiB = ARGON2_MEMORY_KIB,
                iterations = ARGON2_ITERATIONS,
                parallelism = 1,
                length = Mailbox.KEY_SIZE,
            )
        try {
            return Mailbox(
                topic = Base64Url.encode(crypto.hkdfSha256(secret, ByteArray(0), "topic".encodeToByteArray(), Mailbox.TOPIC_SIZE)),
                key = crypto.hkdfSha256(secret, ByteArray(0), "box".encodeToByteArray(), Mailbox.KEY_SIZE),
            )
        } finally {
            secret.fill(0)
        }
    }

    /** 随机的收信地址，与设备码无关。 */
    fun randomMailbox(): Mailbox = Mailbox(Base64Url.encode(crypto.randomBytes(Mailbox.TOPIC_SIZE)), crypto.randomBytes(Mailbox.KEY_SIZE))

    /** `0x01 ‖ nonce(12) ‖ AES-256-GCM(key, nonce, 公钥(32) ‖ 签名(64) ‖ JSON)`，附加数据绑定主题。 */
    suspend fun seal(
        mailbox: Mailbox,
        identity: IdentityKeyStore,
        publicKey: ByteArray,
        message: PublicMessage,
    ): ByteArray {
        val body = ProtocolJson.encodeToString(PublicMessage.serializer(), message).encodeToByteArray()
        val signature = identity.sign(signedContent(mailbox.topic, body))
        val nonce = crypto.randomBytes(NONCE_BYTES)
        val sealed = crypto.aesGcmSeal(mailbox.key, nonce, publicKey + signature + body, associatedData(mailbox.topic))
        return byteArrayOf(VERSION) + nonce + sealed
    }

    /** 解开投到 [mailbox] 的信；版本不同、解不开、签名不对或不认识的消息都返回 null。 */
    fun open(
        mailbox: Mailbox,
        payload: ByteArray,
    ): OpenedEnvelope? {
        if (payload.size <= 1 + NONCE_BYTES || payload[0] != VERSION) return null
        val nonce = payload.copyOfRange(1, 1 + NONCE_BYTES)
        val sealed = payload.copyOfRange(1 + NONCE_BYTES, payload.size)
        val plain = crypto.aesGcmOpen(mailbox.key, nonce, sealed, associatedData(mailbox.topic)) ?: return null
        if (plain.size <= PUBLIC_KEY_SIZE + SIGNATURE_BYTES) return null
        val publicKey = plain.copyOfRange(0, PUBLIC_KEY_SIZE)
        val signature = plain.copyOfRange(PUBLIC_KEY_SIZE, PUBLIC_KEY_SIZE + SIGNATURE_BYTES)
        val body = plain.copyOfRange(PUBLIC_KEY_SIZE + SIGNATURE_BYTES, plain.size)
        if (!crypto.ed25519Verify(publicKey, signedContent(mailbox.topic, body), signature)) return null
        val message =
            try {
                ProtocolJson.decodeFromString(PublicMessage.serializer(), body.decodeToString())
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        return OpenedEnvelope(deviceIdOf(publicKey), publicKey, message)
    }

    // 签名绑定主题：投给甲的信不能被原样转投给乙。
    private fun signedContent(
        topic: String,
        body: ByteArray,
    ): ByteArray = SIGN_CONTEXT.encodeToByteArray() + byteArrayOf(0) + topic.encodeToByteArray() + byteArrayOf(0) + body

    private fun associatedData(topic: String): ByteArray = SEAL_CONTEXT.encodeToByteArray() + byteArrayOf(0) + topic.encodeToByteArray()

    private companion object {
        // 域分隔前缀与参数是协议的一部分，发布后不能改；要改就换版本号。
        const val CODE_CONTEXT = "GoRC-public-code-v1"
        const val SIGN_CONTEXT = "GoRC-public-msg-v1"
        const val SEAL_CONTEXT = "GoRC-public-box-v1"
        const val MAILBOX_SALT = "GoRC-public-mailbox-v1"
        const val VERSION: Byte = 1
        const val NONCE_BYTES = 12
        const val SIGNATURE_BYTES = 64
        const val ARGON2_MEMORY_KIB = 19_456
        const val ARGON2_ITERATIONS = 2
        const val FIRST_BODY = 10_000_000_000uL
        const val BODY_COUNT = 90_000_000_000uL
    }
}
