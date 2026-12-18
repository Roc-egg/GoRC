package com.go.rc.core.crypto

/**
 * Web 端的密码学原语（docs/03 §3，ADR-017）：全部用审计过的 @noble 系列——`@noble/curves`（P-256 点运算）、
 * `@noble/hashes`（SHA-256、HMAC、HKDF、Argon2id）、`@noble/ciphers`（AES-256-GCM）；随机数取浏览器 CSPRNG。
 *
 * 不用 WebCrypto 做 HKDF 与 AES-GCM：[CryptoProvider] 是同步接口（协议状态机在 common 里按顺序调用），WebCrypto 只有
 * Promise 接口，Kotlin/Wasm 在浏览器主线程上不能阻塞等待。noble 的 AES 用查表实现，理论上有缓存计时侧信道；能利用它的
 * 只有同一页面里的脚本，而那样的脚本本来就能直接读到会话密钥，所以不构成额外风险。
 *
 * Argon2id（19 MiB、2 轮）在主线程上同步计算，连接时界面会停顿约一秒；只在主控端发起连接时算一次。
 * 异常信息不带任何输入（可能是密钥或口令）。
 */
actual fun platformCryptoProvider(): CryptoProvider = NobleCryptoProvider

internal object NobleCryptoProvider : CryptoProvider {
    override fun randomBytes(size: Int): ByteArray = browserRandomBytes(size)

    override fun sha256(data: ByteArray): ByteArray = jsSha256(sha256, data.toUint8Array()).toByteArray()

    override fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray = jsHmacSha256(hmac, sha256, key.toUint8Array(), data.toUint8Array()).consume()

    override fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray = jsHkdfSha256(hkdf, sha256, inputKeyMaterial.toUint8Array(), salt.toUint8Array(), info.toUint8Array(), length).consume()

    override fun aesGcmSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        require(key.size == AES_256_KEY_SIZE && nonce.size == GCM_NONCE_SIZE) { "AES-GCM 的密钥或 nonce 长度不对" }
        return jsGcmSeal(gcm, key.toUint8Array(), nonce.toUint8Array(), associatedData.toUint8Array(), plaintext.toUint8Array())
            .toByteArray()
    }

    override fun aesGcmOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray? {
        if (key.size != AES_256_KEY_SIZE || nonce.size != GCM_NONCE_SIZE || ciphertext.size < GCM_TAG_SIZE) return null
        return jsGcmOpen(gcm, key.toUint8Array(), nonce.toUint8Array(), associatedData.toUint8Array(), ciphertext.toUint8Array())
            ?.consume()
    }

    override fun argon2id(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        length: Int,
    ): ByteArray = jsArgon2id(argon2id, password.toUint8Array(), salt.toUint8Array(), iterations, memoryKiB, parallelism, length).consume()

    override fun ed25519Verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (publicKey.size != ED25519_KEY_SIZE || signature.size != ED25519_SIGNATURE_SIZE) return false
        return runCatching { nobleEd25519Verify(publicKey, message, signature) }.getOrDefault(false)
    }

    override fun p256ScalarReduce(bytes: ByteArray): ByteArray = jsP256Reduce(p256, bytes.toUint8Array()).consume()

    override fun p256RandomScalar(): ByteArray = jsP256RandomScalar(p256).consume()

    override fun p256MulBase(scalar: ByteArray): ByteArray = point { jsP256MulBase(p256, scalar.checkScalar()) }

    override fun p256Mul(
        scalar: ByteArray,
        point: ByteArray,
    ): ByteArray = point { jsP256Mul(p256, scalar.checkScalar(), point.checkPoint()) }

    override fun p256Add(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = point { jsP256Add(p256, a.checkPoint(), b.checkPoint(), false) }

    override fun p256Subtract(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = point { jsP256Add(p256, a.checkPoint(), b.checkPoint(), true) }

    override fun p256IsValidPoint(point: ByteArray): Boolean =
        point.size == P256_POINT_SIZE && point[0] == SEC1_UNCOMPRESSED && jsP256IsValid(p256, point.toUint8Array())

    /** 点运算的结果：noble 对不在曲线上的输入、零标量、无穷远点都会抛出，统一换成不带输入内容的异常。 */
    private inline fun point(block: () -> JsAny): ByteArray {
        val result =
            try {
                block()
            } catch (e: Throwable) {
                throw IllegalArgumentException("P-256 运算的输入无效或结果为无穷远点")
            }
        return result.toByteArray()
    }

    private fun ByteArray.checkScalar(): JsAny {
        require(size == P256_SCALAR_SIZE) { "P-256 标量必须是 32 字节" }
        return toUint8Array()
    }

    private fun ByteArray.checkPoint(): JsAny {
        require(size == P256_POINT_SIZE && this[0] == SEC1_UNCOMPRESSED) { "P-256 点必须是 65 字节的非压缩格式" }
        return toUint8Array()
    }

    /** 转成 ByteArray 后把 JS 侧的副本清零（派生出的密钥材料）。 */
    private fun JsAny.consume(): ByteArray = toByteArray().also { wipe() }

    private const val AES_256_KEY_SIZE = 32
    private const val GCM_NONCE_SIZE = 12
    private const val GCM_TAG_SIZE = 16
    private const val ED25519_KEY_SIZE = 32
    private const val ED25519_SIGNATURE_SIZE = 64
    private const val P256_SCALAR_SIZE = 32
    private const val P256_POINT_SIZE = 65
    private const val SEC1_UNCOMPRESSED: Byte = 0x04
}

// ---- 调用 noble 的 JS 片段：模块对象作为参数传入（js() 里只能引用参数与全局变量）----

private fun jsSha256(
    hash: JsAny,
    data: JsAny,
): JsAny = js("hash(data)")

private fun jsHmacSha256(
    hmacFn: JsAny,
    hash: JsAny,
    key: JsAny,
    data: JsAny,
): JsAny = js("hmacFn(hash, key, data)")

private fun jsHkdfSha256(
    hkdfFn: JsAny,
    hash: JsAny,
    ikm: JsAny,
    salt: JsAny,
    info: JsAny,
    length: Int,
): JsAny = js("hkdfFn(hash, ikm, salt, info, length)")

private fun jsGcmSeal(
    gcmFn: JsAny,
    key: JsAny,
    nonce: JsAny,
    aad: JsAny,
    plaintext: JsAny,
): JsAny = js("gcmFn(key, nonce, aad).encrypt(plaintext)")

/** 认证失败时 noble 抛出异常，这里换成 null（调用方中止会话，不重试）。 */
private fun jsGcmOpen(
    gcmFn: JsAny,
    key: JsAny,
    nonce: JsAny,
    aad: JsAny,
    ciphertext: JsAny,
): JsAny? = js("{ try { return gcmFn(key, nonce, aad).decrypt(ciphertext); } catch (e) { return null; } }")

private fun jsArgon2id(
    argon2Fn: JsAny,
    password: JsAny,
    salt: JsAny,
    iterations: Int,
    memoryKiB: Int,
    parallelism: Int,
    length: Int,
): JsAny = js("argon2Fn(password, salt, { t: iterations, m: memoryKiB, p: parallelism, dkLen: length })")

// 标量是 32 字节大端；任意长度的大端整数先转成 BigInt 再对阶 n 取模。
private fun jsP256Reduce(
    curve: JsAny,
    bytes: JsAny,
): JsAny =
    js(
        """{
        let value = 0n;
        for (const b of bytes) value = (value << 8n) | BigInt(b);
        let reduced = curve.Point.Fn.create(value);
        const out = new Uint8Array(32);
        for (let i = 31; i >= 0; i--) { out[i] = Number(reduced & 0xffn); reduced >>= 8n; }
        return out;
    }""",
    )

private fun jsP256RandomScalar(curve: JsAny): JsAny = js("curve.utils.randomSecretKey()")

private fun jsP256MulBase(
    curve: JsAny,
    scalar: JsAny,
): JsAny = js("curve.Point.BASE.multiply(curve.Point.Fn.fromBytes(scalar)).toBytes(false)")

private fun jsP256Mul(
    curve: JsAny,
    scalar: JsAny,
    point: JsAny,
): JsAny = js("curve.Point.fromBytes(point).multiply(curve.Point.Fn.fromBytes(scalar)).toBytes(false)")

/** [subtract] 为 true 时求 a − b；结果为无穷远点时 toBytes 抛出。 */
private fun jsP256Add(
    curve: JsAny,
    a: JsAny,
    b: JsAny,
    subtract: Boolean,
): JsAny =
    js(
        """{
        const pa = curve.Point.fromBytes(a);
        const pb = curve.Point.fromBytes(b);
        const sum = subtract ? pa.subtract(pb) : pa.add(pb);
        if (sum.is0()) throw new Error('infinity');
        return sum.toBytes(false);
    }""",
    )

private fun jsP256IsValid(
    curve: JsAny,
    point: JsAny,
): Boolean = js("{ try { return !curve.Point.fromBytes(point).is0(); } catch (e) { return false; } }")
