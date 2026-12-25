package com.go.rc.controlled

import com.go.rc.AutoUnlock
import com.go.rc.AutoUnlockState
import com.go.rc.core.rtc.SessionUnlock
import com.go.rc.core.rtc.UnlockResult
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 自动解锁只对信任的设备生效，密码不对就停用（ADR-035）。 */
class AutoUnlockTest {
    private val calls = mutableListOf<String>()
    private val stored = mutableMapOf<String, String>()
    private var locked = true
    private var realPassword = "正确的密码"

    private val system =
        object : SessionUnlock {
            override fun isLocked() = locked

            override fun wake() = calls.add("wake")

            override fun checkPassword(password: ByteArray) = password.decodeToString() == realPassword

            override fun unlock(password: ByteArray): UnlockResult {
                calls += "unlock"
                return if (password.decodeToString() == realPassword) UnlockResult.UNLOCKED else UnlockResult.WRONG_PASSWORD
            }
        }

    private val secrets =
        object : SecretStore {
            override suspend fun get(name: String) = stored[name]?.encodeToByteArray()

            override suspend fun put(
                name: String,
                value: ByteArray,
            ) {
                stored[name] = value.decodeToString()
            }

            override suspend fun delete(name: String) {
                stored.remove(name)
            }
        }

    private fun TestScope.unlock() = AutoUnlock(system, secrets, { it == "trusted" }, backgroundScope)

    @Test
    fun onlyTheRightPasswordIsSaved() =
        runTest {
            val unlock = unlock()
            assertEquals(false, unlock.enable("错的"))
            assertTrue(stored.isEmpty())
            assertEquals(true, unlock.enable(realPassword))
            assertEquals(AutoUnlockState.ON, unlock.state.value)
            unlock.disable()
            assertTrue(stored.isEmpty(), "关掉后不留下密码")
        }

    @Test
    fun onlyTrustedDevicesUnlockALockedComputer() =
        runTest {
            val unlock = unlock()
            assertFalse(unlock.prepare("trusted"), "没有打开")
            unlock.enable(realPassword)
            assertFalse(unlock.prepare("stranger"))
            locked = false
            assertFalse(unlock.prepare("trusted"), "没有锁着就不碰")
            assertTrue(calls.isEmpty())
            locked = true
            assertTrue(unlock.prepare("trusted"))
            unlock.unlock()
            assertEquals(listOf("wake", "unlock"), calls)
        }

    /** 改过登录密码：输错一次就停用，不让系统锁定账户；重启应用后仍记得是打开的。 */
    @Test
    fun aRejectedPasswordIsForgotten() =
        runTest {
            unlock().enable(realPassword)
            val restarted = unlock()
            realPassword = "改过了"
            assertTrue(restarted.prepare("trusted"))
            restarted.unlock()
            assertEquals(AutoUnlockState.REJECTED, restarted.state.value)
            assertNull(stored[AutoUnlock.SECRET_NAME])
            assertFalse(restarted.prepare("trusted"))
            assertEquals(1, calls.count { it == "unlock" })
        }
}
