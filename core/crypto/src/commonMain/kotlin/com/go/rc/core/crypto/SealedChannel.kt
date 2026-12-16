package com.go.rc.core.crypto

/**
 * 握手认证后的 Sealed 消息加解密（docs/03 §6.3）：
 *
 * ```
 * k_c2s = HKDF(ikm=K_shared, salt=sessionId, info="GoRC-v1 sealed c2s", 32)
 * k_s2c = HKDF(ikm=K_shared, salt=sessionId, info="GoRC-v1 sealed s2c", 32)
 * nonce = 0x00000000 ‖ seq（u64 大端）
 * AAD   = "GoRC-sealed-v1" ‖ sessionId ‖ seq（u64 大端）
 * ```
 *
 * 每个方向独立的 seq 从 0 开始。发送方保证同一密钥下 nonce 不重复；接收方要求 seq 严格递增，重复或回退视为重放。
 * 只处理字节；SealedBody 的 JSON 编解码在会话层。不是线程安全的，调用方负责串行化收、发。
 */
class SealedChannel private constructor(
    private val crypto: CryptoProvider,
    private val sessionId: ByteArray,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
) {
    private var nextSendSeq = 0L
    private var lastReceivedSeq = -1L
    private var destroyed = false

    /** 加密一条消息，返回本方向的下一个 seq 与“密文 ‖ 标签”。 */
    fun seal(plaintext: ByteArray): SealedFrame {
        check(!destroyed) { "Sealed 通道已关闭" }
        val seq = nextSendSeq++
        return SealedFrame(seq, crypto.aesGcmSeal(sendKey, nonce(seq), plaintext, associatedData(seq)))
    }

    /**
     * 解密对端的一条消息。
     *
     * @throws SealedChannelException seq 没有严格递增（重放、回退）或认证失败（被篡改）；调用方必须中止会话。
     */
    fun open(
        seq: Long,
        ciphertext: ByteArray,
    ): ByteArray {
        check(!destroyed) { "Sealed 通道已关闭" }
        if (seq <= lastReceivedSeq) throw SealedChannelException(SealedChannelException.Reason.REPLAYED)
        val plaintext =
            crypto.aesGcmOpen(receiveKey, nonce(seq), ciphertext, associatedData(seq))
                ?: throw SealedChannelException(SealedChannelException.Reason.AUTHENTICATION_FAILED)
        lastReceivedSeq = seq
        return plaintext
    }

    /** 会话结束后立即清零方向密钥（docs/03 §6.3）。 */
    fun destroy() {
        destroyed = true
        sendKey.fill(0)
        receiveKey.fill(0)
    }

    private fun nonce(seq: Long): ByteArray = ByteArray(NONCE_PREFIX_SIZE) + seq.toBigEndian()

    private fun associatedData(seq: Long): ByteArray = AAD_PREFIX + sessionId + seq.toBigEndian()

    companion object {
        private const val NONCE_PREFIX_SIZE = 4
        private const val KEY_SIZE = 32
        private val AAD_PREFIX = "GoRC-sealed-v1".encodeToByteArray()
        private val INFO_C2S = "GoRC-v1 sealed c2s".encodeToByteArray()
        private val INFO_S2C = "GoRC-v1 sealed s2c".encodeToByteArray()

        /** 主控端：用 c2s 发送、用 s2c 接收。[sharedKey] 为 SPAKE2+ 的 K_shared，调用方随后自行清零。 */
        fun forController(
            crypto: CryptoProvider,
            sharedKey: ByteArray,
            sessionId: ByteArray,
        ): SealedChannel = create(crypto, sharedKey, sessionId, controller = true)

        /** 被控端：用 s2c 发送、用 c2s 接收。 */
        fun forControlled(
            crypto: CryptoProvider,
            sharedKey: ByteArray,
            sessionId: ByteArray,
        ): SealedChannel = create(crypto, sharedKey, sessionId, controller = false)

        private fun create(
            crypto: CryptoProvider,
            sharedKey: ByteArray,
            sessionId: ByteArray,
            controller: Boolean,
        ): SealedChannel {
            require(sessionId.size == Spake2Plus.SESSION_ID_SIZE) { "sessionId 应为 ${Spake2Plus.SESSION_ID_SIZE} 字节" }
            val c2s = crypto.hkdfSha256(sharedKey, sessionId, INFO_C2S, KEY_SIZE)
            val s2c = crypto.hkdfSha256(sharedKey, sessionId, INFO_S2C, KEY_SIZE)
            return if (controller) {
                SealedChannel(crypto, sessionId.copyOf(), c2s, s2c)
            } else {
                SealedChannel(crypto, sessionId.copyOf(), s2c, c2s)
            }
        }

        private fun Long.toBigEndian(): ByteArray = ByteArray(8) { index -> (this ushr (56 - 8 * index)).toByte() }
    }
}

/** 一条已加密的消息：本方向的 [seq] 与“密文 ‖ 16 字节标签”。 */
class SealedFrame(
    val seq: Long,
    val ciphertext: ByteArray,
)

/** Sealed 消息无法接受：按 docs/03 §6.3 中止会话（界面提示“检测到连接被篡改”）。 */
class SealedChannelException(
    val reason: Reason,
) : Exception("Sealed 消息无效：$reason") {
    enum class Reason {
        /** seq 重复或回退。 */
        REPLAYED,

        /** AES-GCM 认证失败：密文、seq 或会话不匹配。 */
        AUTHENTICATION_FAILED,
    }
}

/**
 * identity-proof（docs/03 §6.3）：SPAKE2+ 只证明对方知道口令，这里再证明对方持有所声明的 Ed25519 身份私钥。
 * 签名内容 `"GoRC-identity-v1" ‖ 0x00 ‖ SHA-256(TT)`；SHA-256(TT) 即 [Spake2PlusResult.transcriptHash]。
 */
object IdentityProof {
    private val PREFIX = "GoRC-identity-v1".encodeToByteArray()

    fun message(transcriptHash: ByteArray): ByteArray = PREFIX + byteArrayOf(0) + transcriptHash

    /** 用本机身份私钥签名（私钥不离开 [IdentityKeyStore]）。 */
    suspend fun sign(
        identity: IdentityKeyStore,
        transcriptHash: ByteArray,
    ): ByteArray = identity.sign(message(transcriptHash))

    fun verify(
        crypto: CryptoProvider,
        publicKey: ByteArray,
        transcriptHash: ByteArray,
        signature: ByteArray,
    ): Boolean = crypto.ed25519Verify(publicKey, message(transcriptHash), signature)
}
