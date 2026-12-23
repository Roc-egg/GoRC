package com.go.rc.core.crypto

/** 免密连接里的角色。两边签名用不同的标签，一方的签名不能反射回去当作另一方的。 */
enum class TrustRole(
    internal val label: String,
) {
    CONTROLLER("GoRC-trust-v1 controller"),
    CONTROLLED("GoRC-trust-v1 controlled"),
}

/**
 * 信任设备的免密密钥交换（docs/03 §6.4，ADR-027）：双方各出一个临时 P-256 公钥，用 Ed25519 身份私钥对转录签名。
 *
 * ```
 * 转录 = "GoRC-trust-v1" ‖ sessionId ‖ 主控端身份公钥 ‖ 被控端身份公钥 ‖ eC ‖ eS
 * H = SHA-256(转录)
 * K_shared = HKDF(ikm = ECDH(eC, eS) 的 x 坐标, salt = H, info = "GoRC-v1 trusted", 32)
 * ```
 *
 * 这里只编排顺序，点运算、哈希、签名都经 [CryptoProvider] 与 [IdentityKeyStore]（ADR-017）。
 * 用 [start] 创建。不是线程安全的；一次握手用一个实例，结束后调用 [destroy]。
 */
class TrustKeyExchange internal constructor(
    private val crypto: CryptoProvider,
    private val role: TrustRole,
    private val sessionId: ByteArray,
    private val controllerKey: ByteArray,
    private val controlledKey: ByteArray,
    private val scalar: ByteArray,
) {
    init {
        // 各项长度固定，转录直接拼接才没有歧义。
        require(sessionId.size == Spake2Plus.SESSION_ID_SIZE) { "sessionId 应为 ${Spake2Plus.SESSION_ID_SIZE} 字节" }
        require(controllerKey.size == IDENTITY_KEY_SIZE && controlledKey.size == IDENTITY_KEY_SIZE) { "身份公钥应为 $IDENTITY_KEY_SIZE 字节" }
    }

    /** 本方的临时公钥（65 字节 SEC1 非压缩格式），发给对方。 */
    val ephemeral: ByteArray = crypto.p256MulBase(scalar)

    /** 用对方的临时公钥算出转录哈希与会话密钥；对方给的点无效时返回 null，调用方必须中止。 */
    fun agree(peerEphemeral: ByteArray): SharedSecrets? {
        if (peerEphemeral.size != Spake2Plus.POINT_SIZE || !crypto.p256IsValidPoint(peerEphemeral)) return null
        val (controllerShare, controlledShare) =
            if (role == TrustRole.CONTROLLER) ephemeral to peerEphemeral else peerEphemeral to ephemeral
        val hash = crypto.sha256(TRANSCRIPT_PREFIX + sessionId + controllerKey + controlledKey + controllerShare + controlledShare)
        val point =
            try {
                crypto.p256Mul(scalar, peerEphemeral)
            } catch (_: Exception) {
                return null
            }
        val x = point.copyOfRange(1, 1 + Spake2Plus.SCALAR_SIZE)
        try {
            return SharedSecrets(crypto.hkdfSha256(x, hash, SHARED_KEY_INFO, SHARED_KEY_SIZE), hash)
        } finally {
            point.fill(0)
            x.fill(0)
        }
    }

    /** 用本机身份私钥对转录签名。 */
    suspend fun sign(
        identity: IdentityKeyStore,
        secrets: SharedSecrets,
    ): ByteArray = identity.sign(message(role, secrets.transcriptHash))

    /** 校验对方的签名；公钥是本机保存的那一个，不是对方这次声称的。 */
    fun verifyPeer(
        secrets: SharedSecrets,
        signature: ByteArray,
    ): Boolean =
        when (role) {
            TrustRole.CONTROLLER -> {
                crypto.ed25519Verify(controlledKey, message(TrustRole.CONTROLLED, secrets.transcriptHash), signature)
            }

            TrustRole.CONTROLLED -> {
                crypto.ed25519Verify(controllerKey, message(TrustRole.CONTROLLER, secrets.transcriptHash), signature)
            }
        }

    fun destroy() {
        scalar.fill(0)
    }

    private fun message(
        signer: TrustRole,
        transcriptHash: ByteArray,
    ): ByteArray = signer.label.encodeToByteArray() + byteArrayOf(0) + transcriptHash

    companion object {
        private const val IDENTITY_KEY_SIZE = 32
        private const val SHARED_KEY_SIZE = 32
        private val TRANSCRIPT_PREFIX = "GoRC-trust-v1".encodeToByteArray()
        private val SHARED_KEY_INFO = "GoRC-v1 trusted".encodeToByteArray()

        /** 开始一次免密连接，每次都用新的临时密钥。 */
        fun start(
            crypto: CryptoProvider,
            role: TrustRole,
            sessionId: ByteArray,
            controllerKey: ByteArray,
            controlledKey: ByteArray,
        ): TrustKeyExchange = TrustKeyExchange(crypto, role, sessionId, controllerKey, controlledKey, crypto.p256RandomScalar())
    }
}
