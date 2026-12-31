package com.go.rc

import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SecretStoreException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 固定密码的保存（ADR-046）。没有原生引擎的环境跳过。 */
class PermanentPasswordTest {
    private val secrets = MemorySecrets()

    private fun withCrypto(body: suspend TestScope.(CryptoProvider) -> Unit) =
        runTest {
            val crypto = runCatching { platformCryptoProvider() }.getOrNull() ?: return@runTest println("跳过：没有原生引擎")
            body(crypto)
        }

    @Test
    fun survivesRestartWithoutStoringThePassword() =
        withCrypto { crypto ->
            val first = PermanentPassword(crypto, secrets, this)
            assertTrue(first.set("Home-server 2026"))
            assertTrue(first.isSet.value)
            val stored = assertNotNull(secrets.values[PermanentPassword.SECRET_NAME])
            assertFalse("Home" in stored.decodeToString(), "只保存验证值")

            val second = PermanentPassword(crypto, secrets, this)
            second.isSet.first { it }
            assertContentEquals(first.currentVerifier()?.encode(), second.currentVerifier()?.encode())

            assertTrue(second.remove())
            assertNull(second.currentVerifier())
            assertFalse(PermanentPassword.SECRET_NAME in secrets.values)
        }

    @Test
    fun keepsTheOldOneWhenSavingFails() =
        withCrypto { crypto ->
            val password = PermanentPassword(crypto, secrets, this)
            assertTrue(password.set("Home-server 2026"))
            val before = password.currentVerifier()?.encode()
            secrets.broken = true
            assertFalse(password.set("Another-one 2027"))
            assertContentEquals(before, password.currentVerifier()?.encode())
            // 删不掉也要马上停用。
            assertFalse(password.remove())
            assertNull(password.currentVerifier())
        }

    @Test
    fun refusesWeakPasswordsAndUnreadableRecords() =
        withCrypto { crypto ->
            secrets.values[PermanentPassword.SECRET_NAME] = byteArrayOf(9, 9, 9)
            val password = PermanentPassword(crypto, secrets, this)
            assertNotNull(AccessPassword.validatePermanent("password1"))
            assertFailsWith<IllegalArgumentException> { password.set("password1") }
            assertTrue(password.set("Home-server 2026"), "读不出旧的也能重新设")
        }

    @Test
    fun namesTheFirstThingThatWouldCutItOff() {
        assertEquals(
            UnattendedProblem.NOT_STARTED_WITH_SYSTEM,
            unattendedProblem(autostart = false, keepRunning = false, keepAwake = false),
        )
        assertEquals(UnattendedProblem.QUITS_WITH_WINDOW, unattendedProblem(autostart = true, keepRunning = false, keepAwake = false))
        assertEquals(UnattendedProblem.SLEEPS, unattendedProblem(autostart = null, keepRunning = null, keepAwake = false))
        assertNull(unattendedProblem(autostart = true, keepRunning = true, keepAwake = true))
        assertNull(unattendedProblem(autostart = null, keepRunning = null, keepAwake = null), "本机没有的不算")
    }

    private class MemorySecrets : SecretStore {
        val values = mutableMapOf<String, ByteArray>()
        var broken = false

        override suspend fun get(name: String): ByteArray? = values[name]?.copyOf()

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            if (broken) throw SecretStoreException("测试：存不进去")
            values[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            if (broken) throw SecretStoreException("测试：删不掉")
            values.remove(name)
        }
    }
}
