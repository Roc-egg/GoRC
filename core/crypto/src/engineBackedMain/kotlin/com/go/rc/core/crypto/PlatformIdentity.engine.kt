package com.go.rc.core.crypto

import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.NativeEngine
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 原生平台（Android、iOS、鸿蒙、Windows、macOS）的设备身份：Ed25519 由原生引擎（OpenSSL）生成与签名，
 * 32 字节私钥种子只存平台安全存储（docs/03 §4.1）。
 *
 * @throws com.go.rc.core.engine.EngineUnavailableException 原生引擎不可用。
 */
actual fun platformIdentityKeyStore(secrets: SecretStore): IdentityKeyStore {
    val engine = Engines.load() ?: throw UnsupportedOperationException("当前平台没有原生引擎")
    return EngineIdentityKeyStore(engine, secrets)
}

internal class EngineIdentityKeyStore(
    private val engine: NativeEngine,
    private val secrets: SecretStore,
) : IdentityKeyStore {
    private val mutex = Mutex()

    override suspend fun publicKey(): ByteArray = withSeed { seed -> engine.ed25519PublicKey(seed) }

    override suspend fun sign(message: ByteArray): ByteArray = withSeed { seed -> engine.ed25519Sign(seed, message) }

    override suspend fun reset() {
        mutex.withLock { secrets.delete(IDENTITY_SECRET_NAME) }
    }

    // 种子每次从安全存储读取、用完清零，不在内存里常驻；签名只发生在登录信令与建立会话时，代价可以接受。
    private suspend fun <T> withSeed(block: (ByteArray) -> T): T =
        mutex.withLock {
            val seed =
                secrets.get(IDENTITY_SECRET_NAME) ?: engine.ed25519Generate().let { pair ->
                    secrets.put(IDENTITY_SECRET_NAME, pair.seed)
                    pair.seed
                }
            try {
                check(seed.size == ED25519_SEED_SIZE) { "安全存储中的身份种子长度异常（${seed.size}）" }
                block(seed)
            } finally {
                seed.fill(0)
            }
        }
}
