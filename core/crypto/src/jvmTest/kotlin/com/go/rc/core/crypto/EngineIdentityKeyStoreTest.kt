package com.go.rc.core.crypto

import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.NativeEngine
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 设备身份（原生引擎 Ed25519 + 安全存储）。安全存储用内存替身：真实钥匙串里的同名条目就是本机桌面应用的身份，测试不能碰。
 */
class EngineIdentityKeyStoreTest {
    @Test
    fun publicKeyIsStableAndSeedLivesOnlyInSecretStore() =
        runTest {
            val engine = engineOrSkip() ?: return@runTest
            val secrets = MemorySecretStore()
            val identity = EngineIdentityKeyStore(engine, secrets)
            val first = identity.publicKey()
            assertEquals(32, first.size)
            assertContentEquals(first, identity.publicKey(), "同一身份的公钥应当不变")
            val seed = assertNotNull(secrets.values[IDENTITY_SECRET_NAME], "首次使用应把种子写进安全存储")
            assertEquals(ED25519_SEED_SIZE, seed.size)
            assertContentEquals(first, EngineIdentityKeyStore(engine, secrets).publicKey(), "重新创建后应读回同一身份")
        }

    @Test
    fun signaturesVerifyWithThePublicKey() =
        runTest {
            val engine = engineOrSkip() ?: return@runTest
            val identity = EngineIdentityKeyStore(engine, MemorySecretStore())
            val message = "GoRC-signal-auth-v1".encodeToByteArray()
            val signature = identity.sign(message)
            assertTrue(engine.ed25519Verify(identity.publicKey(), message, signature), "身份签名应能用公钥验证")
            assertFalse(engine.ed25519Verify(identity.publicKey(), "other".encodeToByteArray(), signature))
        }

    @Test
    fun resetCreatesANewIdentity() =
        runTest {
            val engine = engineOrSkip() ?: return@runTest
            val identity = EngineIdentityKeyStore(engine, MemorySecretStore())
            val before = identity.publicKey()
            identity.reset()
            assertFalse(before.contentEquals(identity.publicKey()), "重置后应生成新的身份")
        }

    @Test
    fun corruptedSeedIsRejected() =
        runTest {
            val engine = engineOrSkip() ?: return@runTest
            val secrets = MemorySecretStore().apply { values[IDENTITY_SECRET_NAME] = ByteArray(5) }
            assertFailsWith<IllegalStateException>("长度异常的种子不能被当作身份使用") {
                EngineIdentityKeyStore(engine, secrets).publicKey()
            }
        }

    private fun engineOrSkip(): NativeEngine? {
        val path = System.getProperty("gorc.engine.library").orEmpty()
        if (path.isNotEmpty() && File(path).isFile) return Engines.load()
        if (System.getProperty("gorc.engine.required").toBoolean()) fail("要求运行引擎测试，但找不到 $path")
        println("跳过：本机未构建原生引擎（$path）")
        return null
    }

    private class MemorySecretStore : SecretStore {
        val values = mutableMapOf<String, ByteArray>()

        override suspend fun get(name: String): ByteArray? = values[name]?.copyOf()

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            values[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }
}
