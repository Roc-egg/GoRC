package com.go.rc.core.engine

/**
 * 端到端加密握手用的引擎原语（engine.h 的 `gorc_hmac_sha256`、`gorc_hkdf_sha256`、`gorc_aes_gcm_*`、`gorc_argon2id`、
 * `gorc_p256_*`，docs/03 §3）。全部由 OpenSSL 实现，这里只做长度校验与错误码转换（ADR-017）。
 *
 * 只给 core:crypto 的 CryptoProvider 用；其他模块经 CryptoProvider 调用，不直接依赖这里。
 * 错误一律抛 [EngineException]（错误码为 engine.h 的 `GORC_ERR_*`），只有 [aesGcmOpen] 的认证失败返回 null。
 */
interface EngineCrypto {
    fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray

    /** RFC 5869；[length] 为 1–[HKDF_SHA256_MAX_LENGTH]。 */
    fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray

    /** 返回密文 ‖ 16 字节标签。 */
    fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    /** 认证失败返回 null（engine.h 的 `GORC_ERR_AUTH_FAILED`）。 */
    fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray?

    /** 阻塞且占用 [memoryKiB] 内存，不要在界面线程调用。 */
    fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray

    /** 任意长度大端整数 mod n，返回 32 字节标量。 */
    fun p256ScalarReduce(bytes: ByteArray): ByteArray

    /** [1, n) 内的随机标量。 */
    fun p256RandomScalar(): ByteArray

    fun p256MulBase(scalar: ByteArray): ByteArray

    fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray

    fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray

    fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray

    /** 65 字节 SEC1 非压缩点在曲线上且不是无穷远点。 */
    fun p256IsValidPoint(point: ByteArray): Boolean
}

const val HMAC_SHA256_LENGTH: Int = 32
const val HKDF_SHA256_MAX_LENGTH: Int = 8160
const val AES_256_KEY_LENGTH: Int = 32
const val AES_GCM_NONCE_LENGTH: Int = 12
const val AES_GCM_TAG_LENGTH: Int = 16
const val P256_SCALAR_LENGTH: Int = 32
const val P256_POINT_LENGTH: Int = 65

/** engine.h 的 `GORC_ERR_AUTH_FAILED`：AEAD 认证失败。 */
const val GORC_ERR_AUTH_FAILED: Int = -8

/** 调用前在 Kotlin 侧校验的公共部分：参数错误以 [IllegalArgumentException] 报出，不进入原生代码。 */
internal fun requireGcmArguments(
    key: ByteArray,
    nonce: ByteArray,
) {
    requireLength(key, AES_256_KEY_LENGTH, "AES-256 密钥")
    requireLength(nonce, AES_GCM_NONCE_LENGTH, "AES-GCM nonce")
}

internal fun requireHkdfLength(length: Int) {
    require(length in 1..HKDF_SHA256_MAX_LENGTH) { "HKDF 输出长度超出范围：$length" }
}
