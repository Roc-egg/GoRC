package com.go.rc.update

import com.go.rc.core.storage.SecretStore
import com.go.rc.core.storage.SecretStoreException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 更新时把机密交给新版本（ADR-039）：两边用真实的进程与标准输入对接。启动器是 shell 脚本，Windows 上跳过。 */
class SecretHandoverTest {
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val root: File = Files.createTempDirectory("gorc handover").toFile()
    private val received = File(root, "received")

    private class MemorySecretStore : SecretStore {
        val entries = mutableMapOf<String, ByteArray>()
        var failing: String? = null

        override suspend fun get(name: String): ByteArray? {
            if (name == failing) throw SecretStoreException("用户拒绝")
            return entries[name]?.copyOf()
        }

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            entries[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            entries.remove(name)
        }
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    /** 代替新版本：执行 [script]，参数与标准输入都和真的一样。 */
    private fun app(script: String): File {
        val launcher = File(root, "新 版本.app/Contents/MacOS/GoRC")
        launcher.parentFile.mkdirs()
        launcher.writeText("#!/bin/sh\n$script\n")
        launcher.setExecutable(true)
        return File(root, "新 版本.app")
    }

    private val keeping get() = app("""[ "${'$'}*" = "$TAKE_OVER_ARGUMENT" ] || exit 3; cat > "${received.path}"""")

    @Test
    fun newVersionReceivesExactlyWhatTheOldOneHad() =
        runBlocking {
            if (windows) return@runBlocking
            val old = MemorySecretStore()
            old.entries["identity.ed25519"] = ByteArray(32) { (it * 9 - 100).toByte() }
            old.entries["login-password"] = "密码 with space\n换行".encodeToByteArray()
            assertTrue(handOverSecrets(keeping, old))

            val new = MemorySecretStore()
            assertTrue(takeOverSecrets(received.inputStream(), new))
            assertEquals(old.entries.keys, new.entries.keys, "没有的条目不建")
            for ((name, value) in old.entries) assertContentEquals(value, new.entries[name])
        }

    /** 传到一半断了：一项也不接，留着旧的。 */
    @Test
    fun incompleteInputChangesNothing() =
        runBlocking {
            if (windows) return@runBlocking
            val old = MemorySecretStore().apply { entries["identity.ed25519"] = ByteArray(32) { 7 } }
            assertTrue(handOverSecrets(keeping, old))
            val whole = received.readBytes()
            for (length in 0 until whole.size - 1) {
                val new = MemorySecretStore()
                val done = takeOverSecrets(whole.copyOf(length).inputStream(), new)
                assertFalse(done, "只收到 $length 字节")
                assertTrue(new.entries.isEmpty())
            }
            val broken = "identity.ed25519 不是Base64\nend\n".encodeToByteArray()
            assertFalse(takeOverSecrets(broken.inputStream(), MemorySecretStore()))
        }

    /** 系统不让新版本读自己写的条目时，要让旧版本知道没有交成。 */
    @Test
    fun entriesThatCannotBeReadBackAreNotTakenOver() {
        val new = MemorySecretStore().apply { failing = "identity.ed25519" }
        assertFalse(takeOverSecrets("identity.ed25519 AQID\nend\n".encodeToByteArray().inputStream(), new))
    }

    /** 更新不能因为交接失败而停下来。 */
    @Test
    fun failuresAreReportedInTime() =
        runBlocking {
            if (windows) return@runBlocking
            val old = MemorySecretStore().apply { entries["identity.ed25519"] = ByteArray(32) }
            assertFalse(handOverSecrets(app("cat > /dev/null; exit 1"), old))
            assertFalse(handOverSecrets(app("exec sleep 30"), old, timeout = 300.milliseconds))
            assertFalse(handOverSecrets(File(root, "不存在.app"), old))
        }

    @Test
    fun unreadableEntriesDoNotStopTheOthers() =
        runBlocking {
            if (windows) return@runBlocking
            val old = MemorySecretStore()
            old.entries["identity.ed25519"] = ByteArray(32) { 5 }
            old.entries["relay-credential"] = byteArrayOf(1)
            old.failing = "relay-credential"
            assertTrue(handOverSecrets(keeping, old, timeout = 10.seconds))
            assertEquals(listOf("identity.ed25519", "end"), received.readLines().map { it.substringBefore(' ') })
        }
}
