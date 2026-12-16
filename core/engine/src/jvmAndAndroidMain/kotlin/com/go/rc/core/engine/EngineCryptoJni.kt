package com.go.rc.core.engine

/**
 * 握手原语的 JNI 桥（native/engine/src/jni/crypto_jni.cpp），由 JNI_OnLoad 用 RegisterNatives 注册。
 * 类名、方法名和签名改动时两边必须同时改；Android 发布版的混淆规则见 androidApp/proguard-rules.pro。
 *
 * 输出数组由调用方按 C API 要求的长度分配；返回 engine.h 的 `GORC_OK` / `GORC_ERR_*`。
 */
internal object EngineCryptoJni {
    @JvmStatic external fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        out: ByteArray,
    ): Int

    @JvmStatic external fun p256ScalarReduce(
        bytes: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun p256ScalarRandom(out: ByteArray): Int

    @JvmStatic external fun p256MulBase(
        scalar: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun p256Add(
        a: ByteArray,
        b: ByteArray,
        out: ByteArray,
    ): Int

    @JvmStatic external fun p256Sub(
        a: ByteArray,
        b: ByteArray,
        out: ByteArray,
    ): Int

    /** 有效返回 1，无效 0，参数错误为负数。 */
    @JvmStatic external fun p256PointCheck(point: ByteArray): Int
}

internal object JniEngineCrypto : EngineCrypto {
    override fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray = ByteArray(HMAC_SHA256_LENGTH).also { checkEngineResult(EngineCryptoJni.hmacSha256(key, data, it), "HMAC-SHA256") }

    override fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        requireHkdfLength(length)
        return ByteArray(length).also { checkEngineResult(EngineCryptoJni.hkdfSha256(inputKeyMaterial, salt, info, it), "HKDF-SHA256") }
    }

    override fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        requireGcmArguments(key, nonce)
        return ByteArray(plaintext.size + AES_GCM_TAG_LENGTH).also {
            checkEngineResult(EngineCryptoJni.aesGcmSeal(key, nonce, plaintext, associatedData, it), "AES-GCM 加密")
        }
    }

    override fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray? {
        requireGcmArguments(key, nonce)
        if (ciphertext.size < AES_GCM_TAG_LENGTH) return null
        val out = ByteArray(ciphertext.size - AES_GCM_TAG_LENGTH)
        val result = EngineCryptoJni.aesGcmOpen(key, nonce, ciphertext, associatedData, out)
        if (result == GORC_ERR_AUTH_FAILED) return null
        checkEngineResult(result, "AES-GCM 解密")
        return out
    }

    override fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray {
        require(length > 0) { "Argon2id 输出长度无效：$length" }
        return ByteArray(length).also {
            checkEngineResult(EngineCryptoJni.argon2id(password, salt, memoryKiB, iterations, parallelism, it), "Argon2id")
        }
    }

    override fun p256ScalarReduce(bytes: ByteArray): ByteArray =
        ByteArray(P256_SCALAR_LENGTH).also { checkEngineResult(EngineCryptoJni.p256ScalarReduce(bytes, it), "P-256 标量取模") }

    override fun p256RandomScalar(): ByteArray =
        ByteArray(P256_SCALAR_LENGTH).also { checkEngineResult(EngineCryptoJni.p256ScalarRandom(it), "P-256 随机标量") }

    override fun p256MulBase(scalar: ByteArray): ByteArray {
        requireLength(scalar, P256_SCALAR_LENGTH, "P-256 标量")
        return ByteArray(P256_POINT_LENGTH).also { checkEngineResult(EngineCryptoJni.p256MulBase(scalar, it), "P-256 k·G") }
    }

    override fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray {
        requireLength(scalar, P256_SCALAR_LENGTH, "P-256 标量")
        requireLength(point, P256_POINT_LENGTH, "P-256 点")
        return ByteArray(P256_POINT_LENGTH).also { checkEngineResult(EngineCryptoJni.p256Mul(scalar, point, it), "P-256 k·P") }
    }

    override fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray {
        requireLength(a, P256_POINT_LENGTH, "P-256 点")
        requireLength(b, P256_POINT_LENGTH, "P-256 点")
        return ByteArray(P256_POINT_LENGTH).also { checkEngineResult(EngineCryptoJni.p256Add(a, b, it), "P-256 点加") }
    }

    override fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray {
        requireLength(a, P256_POINT_LENGTH, "P-256 点")
        requireLength(b, P256_POINT_LENGTH, "P-256 点")
        return ByteArray(P256_POINT_LENGTH).also { checkEngineResult(EngineCryptoJni.p256Sub(a, b, it), "P-256 点减") }
    }

    override fun p256IsValidPoint(point: ByteArray): Boolean {
        if (point.size != P256_POINT_LENGTH) return false
        return checkEngineResult(EngineCryptoJni.p256PointCheck(point), "P-256 点校验") == 1
    }
}
