package com.go.rc.files

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.OutgoingFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 剪贴板里的文件在磁盘上怎么读、放在哪里、什么时候删（ADR-044）。 */
class ClipboardFilesOnDiskTest {
    private val root: Path = Files.createTempDirectory("gorc-clipboard").toRealPath()
    private var inClipboard: List<Path>? = emptyList()
    private var now = System.currentTimeMillis()
    private val staging = ClipboardStaging(root.resolve("缓存/clipboard-files"), { inClipboard }, { now })
    private val store = assertNotNull(desktopFiles(DevicePlatform.LINUX, staging).clipboard)

    @AfterTest
    fun cleanUp() = deleteTree(root)

    @Test
    fun itemsFromDifferentFoldersGoTogether() =
        runBlocking {
            val first =
                root
                    .resolve("甲")
                    .createDirectories()
                    .resolve("说明.txt")
                    .apply { writeText("一") }
            val second =
                root
                    .resolve("乙")
                    .createDirectories()
                    .resolve("说明.txt")
                    .apply { writeText("二二") }
            val folder = root.resolve("资料").createDirectory()
            folder
                .resolve("内层")
                .createDirectory()
                .resolve("a.txt")
                .writeText("aaa")
            folder.resolve("空的").createDirectory()
            val paths = listOf(first, second, folder).map(Path::toString)
            val found = store.open(paths)
            val names = found.map(OutgoingFile::path)
            assertEquals("说明.txt", names[0])
            assertTrue(names[1] != names[0] && names[1].startsWith("说明") && names[1].endsWith(".txt"), "重名的加编号：${names[1]}")
            assertEquals(setOf("资料/内层/a.txt", "资料/空的"), names.drop(2).toSet())
            assertEquals("二二", found[1].read(0, 100).decodeToString())
            assertEquals(3 + 6 + 3L, store.measure(paths))
            found.forEach { it.close() }
        }

    @Test
    fun missingAndRelativePathsAreRefused() =
        runBlocking<Unit> {
            assertEquals(
                FileProblem.NOT_FOUND,
                assertFailsWith<FileStoreException> { store.open(listOf(root.resolve("没有").toString())) }.problem,
            )
            assertEquals(FileProblem.NOT_FOUND, assertFailsWith<FileStoreException> { store.open(listOf("相对/路径")) }.problem)
            assertEquals(FileProblem.INVALID, assertFailsWith<FileStoreException> { store.open(listOf("/")) }.problem)
        }

    @Test
    fun everyBatchGetsItsOwnFolder() =
        runBlocking {
            val places =
                List(2) {
                    store.receive(2).run {
                        create(listOf("a.txt"), modified = 1_000).run {
                            write("内".encodeToByteArray())
                            close()
                        }
                        publish("a.txt").also { close() }
                    }
                }.map(Path::of)
            assertEquals(listOf("a.txt", "a.txt"), places.map { "${it.fileName}" }, "不同的批不会互相重名")
            assertNotEquals(places[0].parent, places[1].parent)
            assertTrue(places.all { it.readText() == "内" && it.startsWith(root.resolve("缓存/clipboard-files")) })
        }

    @Test
    fun foldersAreRemovedOnlyAfterTheClipboardMovedOn() {
        val old = staging.newFolder().also { it.resolve("a").writeText("x") }
        val used = staging.newFolder().also { it.resolve("b").writeText("x") }
        inClipboard = listOf(used.resolve("b"))
        now += 60 * 60 * 1000
        listOf(old, used).forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(now - 60 * 60 * 1000)) }
        staging.sweep()
        assertFalse(old.exists(), "早就不在剪贴板里了")
        assertTrue(used.exists(), "还能粘贴的不删")

        inClipboard = emptyList()
        now += 10 * 60 * 1000
        staging.sweep()
        assertTrue(used.exists(), "刚换掉：文件管理器可能还在复制")
        inClipboard = null
        now += 60 * 60 * 1000
        staging.sweep()
        assertTrue(used.exists(), "说不出剪贴板里有什么时不删")
        inClipboard = emptyList()
        staging.sweep()
        assertFalse(used.exists())
    }

    @Test
    fun phonesHaveNoClipboardStore() = assertNull(desktopFiles(DevicePlatform.LINUX).clipboard)
}
