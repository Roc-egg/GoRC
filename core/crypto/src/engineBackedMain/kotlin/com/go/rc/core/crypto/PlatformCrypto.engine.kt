package com.go.rc.core.crypto

import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.NativeEngine

/**
 * 原生平台（Android、iOS、鸿蒙、Windows、macOS）的密码学原语：全部经 core:engine 调用原生引擎里的 OpenSSL（ADR-017）。
 *
 * @throws com.go.rc.core.engine.EngineUnavailableException 原生引擎不可用。
 */
actual fun platformCryptoProvider(): CryptoProvider {
    val engine = Engines.load() ?: throw UnsupportedOperationException("当前平台没有原生引擎")
    return EngineCryptoProvider(engine)
}

/** 只做转发：长度校验与错误码转换在 core:engine 的绑定层完成。 */
internal class EngineCryptoProvider(
    private val engine: NativeEngine,
) : CryptoProvider {
    private val crypto = engine.crypto

    override fun randomBytes(size: Int): ByteArray = engine.randomBytes(size)

    override fun sha256(data: ByteArray): ByteArray = engine.sha256(data)

    override fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray = crypto.hmacSha256(key, data)

    override fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray = crypto.hkdfSha256(inputKeyMaterial, salt, info, length)

    override fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray = crypto.aesGcmSeal(key, nonce, plaintext, associatedData)

    override fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray? = crypto.aesGcmOpen(key, nonce, ciphertext, associatedData)

    override fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray = crypto.argon2id(password, salt, memoryKiB, iterations, parallelism, length)

    override fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean = engine.ed25519Verify(publicKey, message, signature)

    override fun p256ScalarReduce(bytes: ByteArray): ByteArray = crypto.p256ScalarReduce(bytes)

    override fun p256RandomScalar(): ByteArray = crypto.p256RandomScalar()

    override fun p256MulBase(scalar: ByteArray): ByteArray = crypto.p256MulBase(scalar)

    override fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray = crypto.p256Mul(scalar, point)

    override fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = crypto.p256Add(a, b)

    override fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = crypto.p256Subtract(a, b)

    override fun p256IsValidPoint(point: ByteArray): Boolean = crypto.p256IsValidPoint(point)
}
