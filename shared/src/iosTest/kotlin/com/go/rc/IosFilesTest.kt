package com.go.rc

import com.go.rc.files.SandboxFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 在 iOS 的文件系统上真的读写一遍（ADR-041）；规则本身由 SandboxFilesTest 在 JVM 上测。 */
class IosFilesTest {
    private val root = Path(NSTemporaryDirectory(), NSUUID().UUIDString).also { SystemFileSystem.createDirectories(it) }
    private val files = SandboxFiles(Dispatchers.IO, "Go远程", IosSystem) { root.toString() }

    @AfterTest
    fun cleanUp() {
        SystemFileSystem.list(root).forEach { SystemFileSystem.delete(it) }
        SystemFileSystem.delete(root)
    }

    @Test
    fun receivedFilesKeepTheirContentAndTime() =
        runBlocking {
            val content = ByteArray(500_000) { (it * 31).toByte() }
            repeat(2) {
                val inbox = files.receive("/", content.size.toLong())
                inbox.create(listOf("照片.jpg"), MODIFIED).run {
                    write(content.copyOfRange(0, 300_000))
                    write(content.copyOfRange(300_000, content.size))
                    close()
                }
                inbox.publish("照片.jpg")
                inbox.close()
            }
            val listed = files.list("/").entries
            assertEquals(setOf("照片.jpg", "照片 (1).jpg"), listed.map { it.name }.toSet())
            assertTrue(listed.all { it.size == content.size.toLong() && it.modified == MODIFIED }, "$listed")
            val file = files.open("/", listOf("照片 (1).jpg")).single()
            assertContentEquals(content.copyOfRange(299_990, 300_010), file.read(299_990, 20))
            file.close()
        }

    @Test
    fun theSystemTellsFreeSpace() {
        assertTrue(checkNotNull(IosSystem.freeBytes(root.toString())) > 0)
    }

    private companion object {
        const val MODIFIED = 1_700_000_000_000
    }
}
