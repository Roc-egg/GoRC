package com.go.rc.core.crypto

/**
 * 端到端加密用到的密码学原语（docs/03-protocol-and-security.md §3）。
 *
 * 原语由各平台的成熟实现提供，Kotlin 只负责协议流程与密钥派生顺序（ADR-017）：
 * - Android、iOS、HarmonyOS、Windows、macOS：原生引擎内的 OpenSSL 3，经 JNI 或 cinterop 调用；
 * - Web：WebCrypto，WebCrypto 不提供的 P-256 点运算与 Argon2id 用审计过的 @noble 系列库。
 *
 * 实现必须是常量时间的，且不得在日志、异常信息中输出任何密钥或口令材料。
 */
interface CryptoProvider {
    /** 密码学安全随机数。 */
    fun randomBytes(size: Int): ByteArray

    fun sha256(data: ByteArray): ByteArray

    fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray

    /** RFC 5869 HKDF-SHA256。 */
    fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray

    /** AES-256-GCM 加密，返回密文 ‖ 16 字节认证标签。 */
    fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    /** AES-256-GCM 解密；认证失败返回 null，调用方必须中止会话而不是重试。 */
    fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray?

    /** Argon2id（docs/03 §6.2 的参数见 [Argon2Params]）。阻塞且占用较多内存，不要在界面线程调用。 */
    fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray

    /** Ed25519 身份签名。私钥由平台安全存储包装，不以明文离开 [IdentityKeyStore]。 */
    fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean

    // ---- SPAKE2+ 需要的 P-256 运算（B3，docs/03 §6.2）----
    // 标量为 32 字节大端（小于 n），点为 65 字节 SEC1 非压缩格式。输入点不在曲线上、是无穷远点，或结果为无穷远点时抛出异常；
    // 处理对端发来的点之前先用 [p256IsValidPoint] 校验。

    /** 任意长度大端整数对阶 n 取模（w0 = w0s mod n）。 */
    fun p256ScalarReduce(bytes: ByteArray): ByteArray

    /** [1, n) 内均匀分布的随机标量。 */
    fun p256RandomScalar(): ByteArray

    /** scalar · G。 */
    fun p256MulBase(scalar: ByteArray): ByteArray

    /** scalar · point。 */
    fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray

    fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray

    /** a − b。 */
    fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray

    /** 在曲线上且不是无穷远点。 */
    fun p256IsValidPoint(point: ByteArray): Boolean
}

/** 设备身份密钥的持有者；私钥保存在 Android Keystore / Keychain / HUKS / DPAPI / 不可导出的 WebCrypto 密钥中。 */
interface IdentityKeyStore {
    /** 32 字节 Ed25519 公钥；首次调用时生成密钥对。 */
    suspend fun publicKey(): ByteArray

    suspend fun sign(message: ByteArray): ByteArray

    /** 重置设备身份：旧设备码与所有信任关系随之失效。 */
    suspend fun reset()
}
