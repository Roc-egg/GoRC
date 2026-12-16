package com.go.rc.core.storage

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class KeychainSecretStoreTest {
    private val store = KeychainSecretStore(service = "com.go.rc.secret.test")

    @Test
    fun putGetDeleteRoundTrip() =
        runTest {
            try {
                store.put("relay-credential", "密码".encodeToByteArray())
            } catch (e: SecretStoreException) {
                // Gradle 在模拟器里直接启动测试程序（没有应用包和签名），系统不给它 Keychain：
                // 返回 errSecNotAvailable（-25291）或 errSecMissingEntitlement（-34018）。这种环境只能跳过，
                // 真机或作为应用运行时会走完整流程。
                val status = NO_KEYCHAIN_STATUSES.firstOrNull { e.message?.contains("OSStatus $it") == true }
                if (status != null) {
                    println("跳过：测试进程没有可用的 Keychain（OSStatus $status）")
                    return@runTest
                }
                throw e
            }
            assertContentEquals("密码".encodeToByteArray(), store.get("relay-credential"))
            store.put("relay-credential", byteArrayOf(1, 2, 3))
            assertContentEquals(byteArrayOf(1, 2, 3), store.get("relay-credential"))
            store.delete("relay-credential")
            assertNull(store.get("relay-credential"))
            store.delete("relay-credential")
        }

    private companion object {
        val NO_KEYCHAIN_STATUSES = listOf(-25291, -34018)
    }
}
