package com.go.rc.files

import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.OutgoingFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.io.files.Path
import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 系统相册当文件夹用的规则（ADR-041）；真正问系统的部分在 iOS 上另外试。 */
class PhotoFilesTest {
    private val home = createTempDirectory("gorc-photos").toFile()
    private val staging = File(home, "photos")
    private val library = MemoryLibrary()
    private var free = Long.MAX_VALUE
    private val photos = files()
    private val sandbox = File(home, "own").apply { mkdirs() }

    @AfterTest
    fun cleanUp() {
        home.deleteRecursively()
    }

    @Test
    fun albumsAndMonthsLookLikeFolders() =
        runBlocking {
            library.add("IMG_1.HEIC", "2025-12-31T16:30:00Z", "旅行")
            library.add("IMG_2.HEIC", "2026-02-10T08:00:00Z", "旅行")
            library.add("IMG_3.MOV", "2026-02-20T08:00:00Z")
            assertEquals(PlaceKind.PHOTOS.code to "photos:/", photos.places().single().let { it.kind to it.path })

            val root = photos.list("photos:/")
            assertEquals(listOf("最近项目", "旅行", "a_b", "按月份 (1)", "按月份"), root.entries.map { it.name }, "名字清洗过，也不会撞上“按月份”")
            assertTrue(root.photos && root.readOnly && root.entries.all { it.folder } && root.parent == null)

            val trip = photos.list("photos:/", "旅行")
            assertEquals(listOf("IMG_2.HEIC", "IMG_1.HEIC"), trip.entries.map { it.name }, "新的在前")
            assertEquals("photos:/旅行" to "photos:/", trip.path to trip.parent)
            assertTrue(trip.photos && !trip.readOnly)
            assertTrue(photos.list("photos:/", "a_b").readOnly, "系统归类的相簿不能存")
            assertEquals(1, library.albumReads, "点进相簿不用把每个相簿再问一遍")

            val months = photos.list("photos:/", "按月份")
            // 按这里的时区算月份：UTC 的 12 月 31 日 16:30 在上海已经是 1 月。
            assertEquals(listOf("2026-02", "2026-01"), months.entries.map { it.name })
            val february = photos.list(months.path, "2026-02")
            assertEquals(listOf("IMG_3.MOV", "IMG_2.HEIC"), february.entries.map { it.name })
            assertEquals("photos:/按月份" to true, february.parent to february.readOnly)
            assertEquals(listOf("IMG_1.HEIC"), photos.list("photos:/按月份/2026-01").entries.map { it.name })
            for (wrong in listOf("photos:/没有", "photos:/按月份/2026-13", "photos:/旅行/更深", "/别处")) {
                assertEquals(FileProblem.NOT_FOUND, problem { photos.list(wrong) }, wrong)
            }
        }

    /** 计数满了会从头来，别人传来的也会重名：勾的是哪一张，取走的就得是哪一张。 */
    @Test
    fun sameNamesStayApart() =
        runBlocking {
            library.add("IMG_1.HEIC", "2026-01-01T00:00:00Z", content = "旧")
            library.add("img_1.heic", "2026-01-02T00:00:00Z", content = "新")
            val names = photos.list("photos:/最近项目").entries.map { it.name }
            assertEquals(listOf("img_1 (1).heic", "IMG_1.HEIC"), names)
            // 列过之后又删了一张、来了一张，编号会变。
            library.items.removeAt(0)
            library.add("IMG_1.HEIC", "2026-01-03T00:00:00Z", content = "更新")
            assertEquals("新", photos.open("photos:/最近项目", listOf("img_1 (1).heic")).single().text())
        }

    @Test
    fun photosAreExportedAndCleanedUpWhenTheBatchEnds() =
        runBlocking {
            library.add("IMG_1.HEIC", "2026-01-01T00:00:00Z", "旅行", content = "一二三")
            library.add("IMG_2.HEIC", "2026-01-02T00:00:00Z", "旅行", content = "四", size = null)
            File(staging, "上次剩下的").apply { mkdirs() }
            val sent = photos.open("photos:/", listOf("旅行"))
            assertFalse(File(staging, "上次剩下的").exists())
            assertEquals(listOf("旅行/IMG_2.HEIC" to 3L, "旅行/IMG_1.HEIC" to 9L), sent.map { it.path to it.size })
            assertEquals(Instant.parse("2026-01-02T00:00:00Z").toEpochMilli(), sent.first().modified)
            assertEquals("四", sent[0].text())
            sent[0].close()
            // 换了连接从断点继续，可能要从前面重新读。
            assertEquals("四", sent[0].text())
            sent.forEach { it.close() }
            sent.forEach { it.release() }
            assertEquals(emptyList(), staging.list().orEmpty().toList())
        }

    @Test
    fun whatCannotBeSentLeavesNothingBehind() =
        runBlocking {
            library.add("IMG_1.HEIC", "2026-01-01T00:00:00Z", size = 5_000_000)
            library.add("IMG_2.HEIC", "2026-01-02T00:00:00Z")
            assertEquals(FileProblem.TOO_MANY, problem { photos.open("photos:/", listOf("按月份")) })
            assertEquals(FileProblem.NOT_FOUND, problem { photos.open("photos:/最近项目", listOf("没有.jpg")) })
            free = 204_000_000
            assertEquals(FileProblem.NO_SPACE, problem { photos.open("photos:/最近项目", listOf("IMG_1.HEIC")) })
            library.add("IMG_3.MOV", "2026-01-03T00:00:00Z", size = null)
            assertEquals(FileProblem.NO_SPACE, problem { photos.open("photos:/最近项目", listOf("IMG_3.MOV")) }, "列表里没说大小的要再问")
            free = Long.MAX_VALUE
            assertEquals(0, library.exported, "放不下就不要开始导出")

            // iCloud 上的要下载很久，用户等不及取消了。
            val started = CompletableDeferred<Unit>()
            library.onExport = {
                started.complete(Unit)
                awaitCancellation()
            }
            val opening = async(Dispatchers.Default) { photos.open("photos:/最近项目", listOf("IMG_2.HEIC")) }
            started.await()
            opening.cancelAndJoin()
            assertEquals(emptyList(), staging.list().orEmpty().toList())
        }

    @Test
    fun longAlbumsAreCutOffAtTheOldEnd() =
        runBlocking {
            repeat(5) { library.add("IMG_$it.HEIC", "2026-01-0${it + 1}T00:00:00Z") }
            val few = files(maxListed = 3)
            val listing = few.list("photos:/最近项目")
            assertEquals(listOf("IMG_4.HEIC", "IMG_3.HEIC", "IMG_2.HEIC") to true, listing.entries.map { it.name } to listing.truncated)
            assertEquals(FileProblem.TOO_MANY, problem { few.open("photos:/", listOf("最近项目")) }, "不能悄悄少取")
        }

    @Test
    fun onlyPhotosAndVideosGoIn() =
        runBlocking {
            library.add("IMG_1.HEIC", "2026-01-01T00:00:00Z", "旅行")
            val inbox = photos.receive("photos:/旅行", 10)
            for (path in listOf(listOf("a.jpg"), listOf("夹子", "a.jpg"), listOf("夹子", "里面", "a.jpg"))) {
                inbox.create(path, 5).run {
                    write(path.joinToString("/").encodeToByteArray())
                    close()
                }
            }
            assertEquals(emptyList(), library.saved, "收齐才存")
            assertEquals("photos:/旅行/a.jpg", inbox.publish("a.jpg"))
            inbox.publish("夹子")
            assertEquals(listOf("旅行 a.jpg=a.jpg", "旅行 a.jpg=夹子/a.jpg", "旅行 a.jpg=夹子/里面/a.jpg"), library.saved)
            assertEquals(FileProblem.NOT_MEDIA, problem { inbox.create(listOf("合同.pdf"), null) })
            inbox.close()
            assertEquals(emptyList(), staging.list().orEmpty().toList())
            for (closed in listOf("photos:/", "photos:/a_b", "photos:/按月份/2026-01")) {
                assertEquals(FileProblem.NO_ACCESS, problem { photos.receive(closed, 1) }, closed)
            }
            assertEquals(FileProblem.INVALID, problem { photos.createFolder("photos:/", "新的") })
        }

    @Test
    fun nothingWorksUntilTheUserAllowsIt() =
        runBlocking {
            library.allowed = false
            assertEquals(PlaceKind.PHOTOS.code, photos.places().single().kind, "没允许也要看得到有这个位置")
            assertEquals(FileProblem.NO_ACCESS, problem { photos.list("photos:/") })
            assertEquals(FileProblem.NO_ACCESS, problem { photos.open("photos:/最近项目", listOf("a")) })
            assertEquals(FileProblem.NO_ACCESS, problem { photos.receive("photos:/最近项目", 1) })
        }

    @Test
    fun ownFilesAndPhotosShareOneStore() =
        runBlocking {
            library.add("IMG_1.HEIC", "2026-01-01T00:00:00Z")
            File(sandbox, "a.txt").writeText("文字")
            val both = PhotosAndFiles(SandboxFiles(Dispatchers.IO, "Go远程", system) { sandbox.path }, photos)
            assertEquals(listOf("/", "photos:/"), both.places().map { it.path })
            assertEquals(listOf("a.txt"), both.list("/").entries.map { it.name })
            assertEquals(listOf("IMG_1.HEIC"), both.list("photos:/最近项目").entries.map { it.name })
            assertEquals("文字", both.open("/", listOf("a.txt")).single().text())
            assertNull(both.list("/").parent)
        }

    private fun files(maxListed: Int = 100) =
        PhotoFiles(Dispatchers.IO, library, system, Path(staging.path), TimeZone.of("Asia/Shanghai"), maxListed)

    private val system
        get() =
            object : SandboxSystem {
                override fun modifiedMillis(path: String) = File(path).lastModified()

                override fun setModifiedMillis(
                    path: String,
                    millis: Long,
                ) {
                    File(path).setLastModified(millis)
                }

                override fun freeBytes(path: String) = free
            }

    private suspend fun OutgoingFile.text() = read(0, size.toInt()).also { assertContentEquals(it, read(0, size.toInt())) }.decodeToString()

    private suspend fun problem(block: suspend () -> Unit) = assertFailsWith<FileStoreException> { block() }.problem

    private class Item(
        val photo: Photo,
        val albums: Set<String>,
        val content: String,
    )

    private companion object {
        const val SLOW_SIZE = 5_000_000L
    }

    private class MemoryLibrary : PhotoLibrary {
        val items = mutableListOf<Item>()
        val saved = mutableListOf<String>()
        var allowed = true
        var exported = 0
        var onExport: suspend () -> Unit = {}
        var albumReads = 0

        fun add(
            name: String,
            taken: String,
            album: String? = null,
            content: String = name,
            size: Long? = content.encodeToByteArray().size.toLong(),
        ) {
            val photo = Photo("id${items.size}/$content", name, size, Instant.parse(taken).toEpochMilli())
            items += Item(photo, setOfNotNull("最近项目", "a/b", "按月份", album), content)
        }

        override suspend fun ensureAccess() {
            if (!allowed) throw FileStoreException(FileProblem.NO_ACCESS)
        }

        override suspend fun monthsTitle() = "按月份"

        override fun albums() =
            also { albumReads += 1 }.let {
                listOf("最近项目", "旅行", "a/b", "按月份").mapNotNull { album ->
                    val inside = items.filter { album in it.albums }.ifEmpty { return@mapNotNull null }
                    PhotoAlbum(album, album, inside.maxOf { it.photo.taken!! }, canAdd = album != "a/b")
                }
            }

        private fun newestFirst() = items.sortedByDescending { it.photo.taken }

        override suspend fun takenTimes() = newestFirst().map { it.photo.taken!! }

        override suspend fun photos(
            query: PhotoQuery,
            limit: Int,
        ) = newestFirst()
            .filter {
                when (query) {
                    is PhotoQuery.Album -> query.id in it.albums
                    is PhotoQuery.Taken -> it.photo.taken!! in query.from until query.until
                }
            }.map { it.photo }
            .let { PhotoList(it.take(limit), truncated = it.size > limit) }

        override suspend fun size(id: String) = SLOW_SIZE.takeIf { items.any { it.photo.id == id && it.photo.size == null } }

        override fun accepts(name: String) = name.substringAfterLast('.').lowercase() in setOf("jpg", "heic", "mov")

        override suspend fun export(
            id: String,
            file: String,
        ) {
            exported += 1
            onExport()
            File(file).writeText(items.first { it.photo.id == id }.content)
        }

        override suspend fun save(
            file: String,
            album: String,
        ) {
            saved += "$album ${File(file).name}=${File(file).readText()}"
            File(file).delete()
        }
    }
}
