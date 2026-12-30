package com.go.rc.files

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.session.link.FileStoreException
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.UserDefinedFileAttributeView
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopFilesTest {
    private val home: Path = Files.createTempDirectory("gorc-files").toRealPath()
    private val folder = home.resolve("收件").createDirectories()
    private val windows = desktopPlatform() == DevicePlatform.WINDOWS

    private val shared = desktopFiles()

    @AfterTest
    fun cleanUp() {
        home.toFile().deleteRecursively()
    }

    @Test
    fun existingFilesAreNeverOverwritten() =
        runBlocking {
            folder.resolve("报告.pdf").writeText("原来的")
            val inbox = shared.receive("$folder", 3)
            inbox.create(listOf("报告.pdf"), 1_700_000_000_000).run {
                write("新的".toByteArray())
                close()
            }
            assertEquals(listOf("报告.pdf"), shared.list("$folder").entries.map { it.name }, "收齐之前看不到")
            assertEquals(folder.resolve("报告 (1).pdf").toString(), inbox.publish("报告.pdf"))
            inbox.close()
            assertEquals("原来的" to "新的", folder.resolve("报告.pdf").readText() to folder.resolve("报告 (1).pdf").readText())
            assertEquals(1_700_000_000_000, folder.resolve("报告 (1).pdf").getLastModifiedTime().toMillis())
            assertEquals(2, folder.listDirectoryEntries().size, "临时目录删掉了")
        }

    /** 没有废纸篓的系统直接删；链接指向别处时，那边的东西不能跟着没了。测试不往真的废纸篓里放东西。 */
    @Test
    fun deletingNeverReachesThroughLinks() =
        runBlocking {
            val phone = DiskFiles(DevicePlatform.ANDROID, findPlaces = { emptyList() })
            val outside = home.resolve("别处").createDirectories().also { it.resolve("重要.txt").writeText("不能删") }
            val album = folder.resolve("相册/子目录").createDirectories().also { it.resolve("a.jpg").writeText("a") }
            if (!windows) Files.createSymbolicLink(album.resolve("链接"), outside)
            folder.resolve("留下.txt").writeText("留")
            assertEquals(DeleteKind.FOREVER, phone.list("$folder").deletes)
            phone.delete("$folder", listOf("相册"))
            assertEquals(listOf("留下.txt"), phone.list("$folder").entries.map { it.name })
            assertEquals("不能删", outside.resolve("重要.txt").readText())
            assertEquals(FileProblem.NOT_FOUND, problem { phone.delete("$folder", listOf("没有")) })
            assertEquals(FileProblem.INVALID, problem { phone.delete("$folder", listOf("../别处")) })
            assertTrue(outside.exists())
        }

    @Test
    fun desktopsUseTheTrash() =
        runBlocking {
            val trashed = mutableListOf<String>()
            val computer = DiskFiles(DevicePlatform.MACOS, findTrash = { { item -> trashed += item.name } }, findPlaces = { emptyList() })
            folder.resolve("a").writeText("a")
            assertEquals(DeleteKind.TRASH, computer.list("$folder").deletes)
            computer.delete("$folder", listOf("a"))
            assertEquals(listOf("a"), trashed)
            assertTrue(folder.resolve("a").exists(), "交给废纸篓就不再自己删")
        }

    @Test
    fun unfinishedItemsAreDeleted() =
        runBlocking {
            val inbox = shared.receive("$folder", 3)
            inbox.create(listOf("照片", "子目录", "a.jpg"), null).close()
            inbox.create(listOf("b.jpg"), null).close()
            inbox.createFolder(listOf("空的"))
            inbox.publish("b.jpg")
            inbox.publish("空的")
            inbox.close()
            assertEquals(setOf("b.jpg", "空的"), folder.listDirectoryEntries().map { it.name }.toSet())
        }

    @Test
    fun receivedFilesAreMarkedAsDownloaded() =
        runBlocking {
            val inbox = shared.receive("$folder", 1)
            inbox.create(listOf("a.command"), null).close()
            val file = Path.of(inbox.publish("a.command"))
            inbox.close()
            when (desktopPlatform()) {
                DevicePlatform.MACOS -> {
                    val view = Files.getFileAttributeView(file, UserDefinedFileAttributeView::class.java)
                    assertTrue(DiskFiles.QUARANTINE_ATTRIBUTE in view.list(), "${view.list()}")
                }

                DevicePlatform.WINDOWS -> {
                    assertTrue("ZoneId=3" in java.io.File("$file:Zone.Identifier").readText())
                }

                else -> {}
            }
        }

    @Test
    fun refusesWhatDoesNotFitOrDoesNotExist() =
        runBlocking {
            assertEquals(FileProblem.NO_SPACE, problem { shared.receive("$folder", Long.MAX_VALUE / 2) })
            assertEquals(FileProblem.NOT_FOUND, problem { shared.receive("${home.resolve("没有")}", 1) })
            assertEquals(FileProblem.NOT_FOUND, problem { shared.list("收件") }, "必须是完整路径")
            assertEquals(FileProblem.NOT_FOUND, problem { shared.open("$folder", listOf("没有")) })
            assertEquals(FileProblem.INVALID, problem { shared.open("$folder", listOf("..")) })
            assertEquals(FileProblem.INVALID, problem { shared.list("$folder", "../收件") })
            assertEquals(FileProblem.EXISTS, problem { shared.createFolder("$home", "收件") })
            assertEquals("a_b", shared.createFolder("$folder", "a/b"), "名字清洗后只有一级")
            val inbox = shared.receive("$folder", 1)
            assertFailsWith<IllegalStateException> { inbox.create(listOf("..", "..", "x"), null) }
            inbox.close()
            assertTrue(!home.resolve("x").exists())
        }

    @Test
    fun hiddenItemsAreListedAndMarked() =
        runBlocking {
            folder.resolve("a.txt").writeText("12345")
            folder.resolve("子目录").createDirectories()
            hide(folder.resolve(".git").createDirectories())
            folder.resolve(".gorc-part-1").createDirectories()
            runCatching { Files.createSymbolicLink(folder.resolve("坏链接"), home.resolve("没有")) }
            val listing = shared.list("$home", "收件")
            assertEquals("$folder" to "$home", listing.path to listing.parent)
            assertEquals(
                setOf(Triple("a.txt", false, 5L), Triple("子目录", true, null), Triple(".git", true, null)),
                listing.entries.map { Triple(it.name, it.folder, it.size) }.toSet(),
                "没收完的临时目录与坏掉的链接不列",
            )
            assertEquals(listOf(".git"), listing.entries.filter { it.hidden }.map { it.name })
            assertTrue(listing.entries.all { it.modified != null } && !listing.truncated)
            assertNull(shared.list(home.root.toString()).parent, "到顶了")
        }

    @Test
    fun foldersAreExpandedWithoutFollowingLinks() =
        runBlocking {
            val photos = folder.resolve("照片").createDirectories()
            photos.resolve("a.txt").writeText("0123456789")
            hide(photos.resolve(".配置").also { it.writeText("x") })
            photos.resolve("空的").createDirectories()
            photos
                .resolve("子目录")
                .createDirectories()
                .resolve("b.txt")
                .writeText("x")
            val secret = home.resolve("别处.txt").also { it.writeText("不该发") }
            runCatching { Files.createSymbolicLink(photos.resolve("链接"), secret) }
            val files = shared.open("$folder", listOf("照片")) + shared.open("$home", listOf("别处.txt"))
            assertEquals(
                setOf("照片/.配置", "照片/a.txt", "照片/空的", "照片/子目录/b.txt", "别处.txt"),
                files.map { it.path }.toSet(),
                "深处的隐藏文件一起传，链接不跟着走",
            )
            assertEquals(listOf("照片/空的"), files.filter { it.isFolder }.map { it.path })
            val file = files.first { it.path == "照片/a.txt" }
            assertEquals(10L, file.size)
            assertContentEquals("345".toByteArray(), file.read(3, 3))
            assertContentEquals("89".toByteArray(), file.read(8, 5), "读到末尾")
            assertEquals(0, file.read(10, 5).size)
            files.forEach { it.close() }
        }

    @Test
    fun usualPlacesExist() =
        runBlocking {
            val places = desktopFiles().places()
            assertEquals(PlaceKind.HOME.code, places.first().kind)
            assertTrue(places.any { it.kind == PlaceKind.DISK.code && it.free != null }, "$places")
            assertTrue(places.all { Path.of(it.path).exists() })
            val linux =
                parseXdgFolders(
                    "# 注释\nXDG_DOWNLOAD_DIR=\"\$HOME/下载\"\nXDG_MUSIC_DIR=\"\$HOME/音乐\"\nXDG_DESKTOP_DIR=\"/data/桌面\"\n",
                    Path.of("/home/me"),
                )
            assertEquals(mapOf(PlaceKind.DOWNLOADS to Path.of("/home/me/下载"), PlaceKind.DESKTOP to Path.of("/data/桌面")), linux)
        }

    private suspend fun problem(block: suspend () -> Unit): FileProblem = assertFailsWith<FileStoreException> { block() }.problem

    private fun hide(path: Path): Path = path.also { if (windows) Files.setAttribute(it, "dos:hidden", true) }
}
