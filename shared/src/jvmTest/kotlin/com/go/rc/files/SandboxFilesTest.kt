package com.go.rc.files

import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileStoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** iOS 与鸿蒙共用的实现；文件系统接口各平台一样，在 JVM 上就能测。 */
class SandboxFilesTest {
    private val outside: File = Files.createTempDirectory("gorc-sandbox").toFile()
    private val root = File(outside, "root").also { it.mkdirs() }
    private var allowed = true
    private var free = Long.MAX_VALUE
    private val files =
        SandboxFiles(
            Dispatchers.IO,
            "Go远程",
            object : SandboxSystem {
                override fun modifiedMillis(path: String): Long = File(path).lastModified()

                override fun setModifiedMillis(
                    path: String,
                    millis: Long,
                ) {
                    File(path).setLastModified(millis)
                }

                override fun freeBytes(path: String): Long = free
            },
        ) { root.path.takeIf { allowed } }

    @AfterTest
    fun cleanUp() {
        outside.deleteRecursively()
    }

    @Test
    fun pathsStartAtTheFolderAndCannotLeaveIt() =
        runBlocking {
            File(outside, "secret").writeText("x")
            File(root, "照片/旅行").mkdirs()
            assertEquals(listOf("Go远程" to "/"), files.places().map { it.name to it.path })
            assertEquals(listOf("照片"), files.list("/").entries.map { it.name })
            assertNull(files.list("/").parent)
            val inner = files.list("/照片", "旅行")
            assertEquals("/照片/旅行" to "/照片", inner.path to inner.parent)
            for (path in listOf("/..", "/照片/../..", "/照片/../../secret")) {
                assertEquals(FileProblem.INVALID, problem { files.list(path) }, path)
            }
            assertEquals(FileProblem.INVALID, problem { files.open("/", listOf("../secret")) })
            assertEquals(FileProblem.NOT_FOUND, problem { files.list("/没有") })
            assertEquals(FileProblem.NOT_FOUND, problem { files.receive("/没有", 1) })
            allowed = false
            assertEquals(FileProblem.NO_ACCESS, problem { files.list("/") })
        }

    @Test
    fun receivedItemsAppearWhenCompleteAndNeverOverwrite() =
        runBlocking {
            File(root, "a.txt").writeText("原来的")
            File(root, ".gorc-part-旧的/b").mkdirs()
            val inbox = files.receive("/", 100)
            inbox.create(listOf("a.txt"), 1_700_000_000_000).run {
                write("新".toByteArray())
                write("的".toByteArray())
                close()
            }
            inbox.create(listOf("没收完", "x"), null).close()
            inbox.createFolder(listOf("空的"))
            assertEquals(listOf("a.txt"), files.list("/").entries.map { it.name }, "收齐之前看不到")
            assertEquals("/a (1).txt", inbox.publish("a.txt"))
            assertEquals("/空的", inbox.publish("空的"))
            assertFailsWith<IllegalStateException> { inbox.create(listOf("..", "x"), null) }
            inbox.close()
            assertEquals(setOf("a.txt", "a (1).txt", "空的"), root.list()!!.toSet(), "临时的与上次剩下的都删了")
            assertEquals("原来的" to "新的", File(root, "a.txt").readText() to File(root, "a (1).txt").readText())
            assertEquals(1_700_000_000_000, File(root, "a (1).txt").lastModified())
            free = 1
            assertEquals(FileProblem.NO_SPACE, problem { files.receive("/", 1) })
        }

    @Test
    fun filesAreReadFromAnyPosition() =
        runBlocking {
            File(root, "照片/空的").mkdirs()
            val bytes = ByteArray(300_000) { (it * 7).toByte() }
            File(root, "照片/a.bin").writeBytes(bytes)
            val found = files.open("/", listOf("照片")).associateBy { it.path }
            assertEquals(setOf("照片/空的", "照片/a.bin"), found.keys)
            assertTrue(found.getValue("照片/空的").isFolder)
            val file = found.getValue("照片/a.bin")
            assertContentEquals(bytes.copyOfRange(0, 200_000), file.read(0, 200_000))
            assertContentEquals(bytes.copyOfRange(200_000, 300_000), file.read(200_000, 262_144))
            assertContentEquals(bytes.copyOfRange(50_000, 50_010), file.read(50_000, 10), "续传时往回跳")
            assertEquals(0, file.read(300_000, 10).size)
            file.close()
            assertContentEquals(bytes.copyOfRange(0, 10), file.read(0, 10), "关了还能重新打开")
            file.close()
        }

    @Test
    fun pickedFilesAreAdopted() =
        runBlocking {
            File(root, "a.txt").writeText("1")
            files.createFolder("/", "资料")
            assertEquals(FileProblem.EXISTS, problem { files.createFolder("/", "资料") })
            files.adopt(File(outside, "a.txt").apply { writeText("2") }.path, "/")
            files.adopt(File(outside, "b.txt").apply { writeText("3") }.path, "/资料")
            assertEquals("2" to "3", File(root, "a (1).txt").readText() to File(root, "资料/b.txt").readText())
        }

    /** 手机上没有废纸篓，删了就没了；链接只删它自己，不进到它指向的地方。 */
    @Test
    fun deletingStaysInsideTheFolder() =
        runBlocking {
            File(root, "相册/子目录").mkdirs()
            File(root, "相册/子目录/a.jpg").writeText("a")
            File(outside, "重要.txt").writeText("不能删")
            val linked = runCatching { Files.createSymbolicLink(File(root, "相册/链接").toPath(), outside.toPath()) }.isSuccess
            File(root, "留下.txt").writeText("留")
            assertEquals(DeleteKind.FOREVER, files.list("/").deletes)
            files.delete("/", listOf("相册"))
            assertEquals(listOf("留下.txt"), files.list("/").entries.map { it.name }, "链接：$linked")
            assertEquals("不能删", File(outside, "重要.txt").readText())
            assertEquals(FileProblem.NOT_FOUND, problem { files.delete("/", listOf("没有")) })
            assertEquals(FileProblem.INVALID, problem { files.delete("/", listOf("..")) })
        }

    private suspend fun problem(block: suspend () -> Unit): FileProblem = assertFailsWith<FileStoreException> { block() }.problem
}
