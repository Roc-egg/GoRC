package com.go.rc.core.crypto

import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** `@noble/curves/ed25519.js` 导出的 `ed25519` 对象中用到的部分（参数与返回值都是 Uint8Array）。 */
internal external interface NobleEd25519 : JsAny {
    fun getPublicKey(secretKey: JsAny): JsAny

    fun sign(
        message: JsAny,
        secretKey: JsAny,
    ): JsAny

    fun verify(
        signature: JsAny,
        message: JsAny,
        publicKey: JsAny,
    ): Boolean
}

/**
 * Web 的设备身份：Ed25519 用 `@noble/curves`，32 字节种子由浏览器 CSPRNG 生成，只存安全存储
 * （IndexedDB 中以不可导出的 WebCrypto AES-GCM 密钥加密，docs/03 §4.1）。
 */
actual fun platformIdentityKeyStore(secrets: SecretStore): IdentityKeyStore = NobleIdentityKeyStore(secrets)

internal class NobleIdentityKeyStore(
    private val secrets: SecretStore,
) : IdentityKeyStore {
    private val mutex = Mutex()

    override suspend fun publicKey(): ByteArray = withSeed { seed -> nobleEd25519PublicKey(seed) }

    override suspend fun sign(message: ByteArray): ByteArray = withSeed { seed -> nobleEd25519Sign(seed, message) }

    override suspend fun reset() {
        mutex.withLock { secrets.delete(IDENTITY_SECRET_NAME) }
    }

    private suspend fun <T> withSeed(block: (ByteArray) -> T): T =
        mutex.withLock {
            val seed =
                secrets.get(IDENTITY_SECRET_NAME) ?: browserRandomBytes(ED25519_SEED_SIZE).also {
                    secrets.put(IDENTITY_SECRET_NAME, it)
                }
            try {
                check(seed.size == ED25519_SEED_SIZE) { "安全存储中的身份种子长度异常（${seed.size}）" }
                block(seed)
            } finally {
                seed.fill(0)
            }
        }
}

internal fun nobleEd25519PublicKey(seed: ByteArray): ByteArray = ed25519.getPublicKey(seed.toUint8Array()).toByteArray()

internal fun nobleEd25519Sign(
    seed: ByteArray,
    message: ByteArray,
): ByteArray = ed25519.sign(message.toUint8Array(), seed.toUint8Array()).toByteArray()

internal fun nobleEd25519Verify(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
): Boolean = ed25519.verify(signature.toUint8Array(), message.toUint8Array(), publicKey.toUint8Array())

/** 浏览器 CSPRNG（`crypto.getRandomValues`）。 */
internal fun browserRandomBytes(size: Int): ByteArray = jsRandomBytes(size).toByteArray()

private fun ByteArray.toUint8Array(): JsAny {
    val array = jsNewUint8Array(size)
    for (index in indices) jsSetByte(array, index, this[index].toInt() and 0xff)
    return array
}

private fun JsAny.toByteArray(): ByteArray = ByteArray(jsLength(this)) { jsGetByte(this, it).toByte() }

private fun jsNewUint8Array(size: Int): JsAny = js("new Uint8Array(size)")

private fun jsSetByte(
    array: JsAny,
    index: Int,
    value: Int,
): Unit = js("array[index] = value")

private fun jsGetByte(
    array: JsAny,
    index: Int,
): Int = js("array[index]")

private fun jsLength(array: JsAny): Int = js("array.length")

private fun jsRandomBytes(size: Int): JsAny = js("globalThis.crypto.getRandomValues(new Uint8Array(size))")
