package com.go.rc.files

import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.protocol.file.SafePath
import com.go.rc.core.session.link.FileBrowser
import com.go.rc.core.session.link.FileInbox
import com.go.rc.core.session.link.FileSink
import com.go.rc.core.session.link.FileStore
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.FolderListing
import com.go.rc.core.session.link.OutgoingFile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** 一张照片或一段视频。[size] 要逐张问系统，照片多时只问得到前面的，旧系统问不到。 */
class Photo(
    val id: String,
    val name: String,
    val size: Long?,
    /** 拍摄时间，Unix 毫秒。 */
    val taken: Long?,
)

class PhotoAlbum(
    val id: String,
    val title: String,
    /** 里面最新一张的拍摄时间。 */
    val latest: Long?,
    /** 能往里存；系统按内容自动归类的（视频、截屏）不行。 */
    val canAdd: Boolean,
)

class PhotoList(
    val photos: List<Photo>,
    /** 后面还有，来不及或太多了，没有列完。 */
    val truncated: Boolean = false,
)

/** 从哪里找照片。 */
sealed interface PhotoQuery {
    class Album(
        val id: String,
    ) : PhotoQuery

    /** 拍摄时间在 [from]（含）到 [until]（不含）之间的，Unix 毫秒。 */
    class Taken(
        val from: Long,
        val until: Long,
    ) : PhotoQuery
}

/** 系统的相册，由宿主提供。都在 [PhotoFiles] 的 `context` 上调用，可以阻塞；出错时抛出 [FileStoreException]。 */
interface PhotoLibrary {
    /** 还没有问过用户就在这里问；没有允许时抛出 [FileProblem.NO_ACCESS]。 */
    suspend fun ensureAccess()

    /** 放着各个月份的那个文件夹叫什么。 */
    suspend fun monthsTitle(): String

    /** 有内容的相簿，“最近项目”在最前。 */
    fun albums(): List<PhotoAlbum>

    /** 每一张的拍摄时间，新的在前。 */
    suspend fun takenTimes(): List<Long>

    /** 新的在前，最多 [limit] 张。照片可能有几万张：对方去看别的时协程被取消，要马上停下。 */
    suspend fun photos(
        query: PhotoQuery,
        limit: Int,
    ): PhotoList

    /** 系统不肯说时为 null。 */
    suspend fun size(id: String): Long?

    /** 这个名字的文件相册收不收。 */
    fun accepts(name: String): Boolean

    /** 把 [id] 的原件（编辑过的为编辑后的样子）写到 [file]；只在 iCloud 上时先下载。 */
    suspend fun export(
        id: String,
        file: String,
    )

    /** 把 [file] 存成一张新的照片或一段视频，放进 [album]；[file] 归系统所有，不用再删。 */
    suspend fun save(
        file: String,
        album: String,
    )
}

/**
 * 把系统相册当作几层文件夹来浏览、取走与存入（ADR-041）：最上面一层是各个相簿和“按月份”，里面是照片与视频，新的在前。
 *
 * 照片没有路径，路径是自己编的：`photos:/相簿名`、`photos:/按月份/2026-12`。名字会重（计数满了从头来、别人传来的），
 * 重的加编号。系统不给文件，要发的先整批导出到 [staging]。
 */
class PhotoFiles(
    override val context: CoroutineContext,
    private val library: PhotoLibrary,
    private val system: SandboxSystem,
    private val staging: Path,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
    private val maxListed: Int = MAX_LISTED,
) : FileStore {
    private val files = SystemFileSystem
    private val mutex = Mutex()

    /** 列过的文件夹里每个名字是哪一张：重名的编号会随照片增减变化，用户勾的是列表上的那一张。 */
    private val listed = mutableMapOf<String, Map<String, Photo>>()

    /** 上次列出的相簿：点进去时不用把每个相簿再问一遍。 */
    private var knownAlbums: List<PhotoAlbum> = emptyList()
    private var cleaned = false

    override suspend fun places() = listOf(FilePlace(PlaceKind.PHOTOS.code, "Photos", ROOT))

    override suspend fun list(
        path: String,
        name: String?,
    ): FolderListing =
        work {
            library.ensureAccess()
            val here = if (name == null) path else path.trimEnd('/') + "/" + name
            when (val place = locate(here)) {
                Place.Root -> {
                    knownAlbums = library.albums()
                    val folders = named(knownAlbums).map { (title, album) -> title to album.latest }
                    val latest = folders.mapNotNull { it.second }.maxOrNull()
                    val months = if (latest == null) emptyList() else listOf(monthsName() to latest)
                    FolderListing(ROOT, null, (folders + months).map { folder(it.first, it.second) }, photos = true, readOnly = true)
                }

                Place.Months -> {
                    val months = library.takenTimes().map { it.month() to it }.distinctBy { it.first }
                    FolderListing(here, ROOT, months.map { folder(it.first, it.second) }, photos = true, readOnly = true)
                }

                is Place.Photos -> {
                    val (photos, truncated) = load(here, place)
                    val shown = photos.map { (name, it) -> FileInfo(name, size = it.size, modified = it.taken) }
                    FolderListing(here, place.parent, shown, truncated, photos = true, readOnly = place.album?.canAdd != true)
                }
            }
        }

    override suspend fun createFolder(
        path: String,
        name: String,
    ): String = throw FileStoreException(FileProblem.INVALID)

    override suspend fun open(
        path: String,
        names: List<String>,
    ): List<OutgoingFile> {
        val folder = newFolder()
        try {
            return work {
                library.ensureAccess()
                val chosen = names.flatMap { choose(path, it) }
                requireSpace(chosen.sumOf { (_, photo) -> photo.size ?: library.size(photo.id) ?: 0 })
                files.createDirectories(folder)
                chosen.mapIndexed { index, (shown, photo) ->
                    coroutineContext.ensureActive()
                    val file = Path(folder, "$index")
                    library.export(photo.id, file.toString())
                    val size = files.metadataOrNull(file)?.size ?: throw FileStoreException(FileProblem.READ_FAILED)
                    Exported(SandboxFile(file, shown, size, photo.taken), file, folder)
                }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable + context) { deleteTree(folder) }
            throw e
        }
    }

    override suspend fun receive(
        into: String,
        totalBytes: Long,
    ): FileInbox =
        work {
            library.ensureAccess()
            val album = (locate(into) as? Place.Photos)?.album?.takeIf { it.canAdd } ?: throw FileStoreException(FileProblem.NO_ACCESS)
            requireSpace(totalBytes)
            Inbox(album, into, newFolder().also { files.createDirectories(it) })
        }

    /** 选中的一项：一张照片，或整个相簿、整个月份。 */
    private suspend fun choose(
        path: String,
        name: String,
    ): List<Pair<String, Photo>> {
        val here = path.trimEnd('/')
        val place = locate(path)
        if (place is Place.Photos) {
            val photo =
                mutex.withLock { listed[here]?.get(name) } ?: load(here, place).first[name]
                    ?: throw FileStoreException(FileProblem.NOT_FOUND)
            return listOf(name to photo)
        }
        val folder = "$here/$name"
        val inside = locate(folder)
        // 一次把整个图库取走多半是点错了，手机上也放不下两份。
        if (inside !is Place.Photos) throw FileStoreException(FileProblem.TOO_MANY)
        val (photos, truncated) = load(folder, inside)
        if (truncated) throw FileStoreException(FileProblem.TOO_MANY)
        return photos.map { (child, photo) -> "$name/$child" to photo }
    }

    /** 每个名字是哪一张，以及是不是没有列完。 */
    private suspend fun load(
        path: String,
        place: Place.Photos,
    ): Pair<Map<String, Photo>, Boolean> {
        val found = library.photos(place.query, maxListed)
        // 从旧到新编号：新拍的不会让已经在的换名字。
        val photos = named(found.photos.asReversed()) { it.name }.asReversed().toMap(LinkedHashMap())
        mutex.withLock { listed[path] = photos }
        return photos to found.truncated
    }

    private suspend fun locate(path: String): Place {
        if (!path.startsWith(ROOT)) throw FileStoreException(FileProblem.NOT_FOUND)
        val segments = path.removePrefix(ROOT).split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return Place.Root
        val months = monthsName()
        if (segments[0] == months) {
            if (segments.size == 1) return Place.Months
            val found = MONTH.matchEntire(segments[1])?.takeIf { segments.size == 2 } ?: throw FileStoreException(FileProblem.NOT_FOUND)
            val (year, month) = found.destructured.toList().map(String::toInt)
            val next = if (month == 12) LocalDate(year + 1, 1, 1) else LocalDate(year, month + 1, 1)
            return Place.Photos(PhotoQuery.Taken(LocalDate(year, month, 1).millis(), next.millis()), ROOT + months, album = null)
        }
        if (segments.size != 1) throw FileStoreException(FileProblem.NOT_FOUND)
        val album = find(segments[0]) ?: throw FileStoreException(FileProblem.NOT_FOUND)
        return Place.Photos(PhotoQuery.Album(album.id), ROOT, album)
    }

    private suspend fun find(title: String): PhotoAlbum? {
        named(knownAlbums).firstOrNull { it.first == title }?.let { return it.second }
        knownAlbums = library.albums()
        return named(knownAlbums).firstOrNull { it.first == title }?.second
    }

    /** 用户自己的相簿也可能叫“按月份”。 */
    private suspend fun named(albums: List<PhotoAlbum>) = named(albums, setOf(monthsName().lowercase())) { it.title }

    private suspend fun monthsName() = SafePath.name(library.monthsTitle())

    private fun folder(
        name: String,
        latest: Long?,
    ) = FileInfo(name, folder = true, modified = latest)

    /** 名字清洗过、互不相同；大小写不同也算重名，取到 Windows 与 macOS 上才不会撞上。 */
    private fun <T> named(
        items: List<T>,
        reserved: Set<String> = emptySet(),
        name: (T) -> String,
    ): List<Pair<String, T>> {
        val used = reserved.toMutableSet()
        return items.map { item ->
            val clean = SafePath.name(name(item))
            val unique =
                generateSequence(0) { it + 1 }
                    .map {
                        if (it ==
                            0
                        ) {
                            clean
                        } else {
                            SafePath.numbered(clean, it)
                        }
                    }.first { used.add(it.lowercase()) }
            unique to item
        }
    }

    private fun requireSpace(bytes: Long) {
        val free = system.freeBytes(staging.parent?.toString() ?: staging.toString())
        if (free != null && free - RESERVED_BYTES < bytes) throw FileStoreException(FileProblem.NO_SPACE)
    }

    private fun newFolder() = Path(staging, Random.nextLong().toULong().toString(36))

    private fun deleteTree(path: Path) {
        if (files.metadataOrNull(path)?.isDirectory == true) files.list(path).forEach(::deleteTree)
        files.delete(path, mustExist = false)
    }

    private suspend fun <T> work(block: suspend () -> T): T =
        withContext(context) {
            // 上次没来得及删的（应用被系统结束）。
            mutex.withLock {
                if (!cleaned) deleteTree(staging)
                cleaned = true
            }
            storing { block() }
        }

    @OptIn(ExperimentalTime::class)
    private fun Long.month(): String =
        Instant.fromEpochMilliseconds(this).toLocalDateTime(timeZone).run {
            "${year.toString().padStart(4, '0')}-${month.number.toString().padStart(2, '0')}"
        }

    @OptIn(ExperimentalTime::class)
    private fun LocalDate.millis(): Long = atStartOfDayIn(timeZone).toEpochMilliseconds()

    private sealed interface Place {
        data object Root : Place

        data object Months : Place

        class Photos(
            val query: PhotoQuery,
            val parent: String,
            /** 按月份看时为 null。 */
            val album: PhotoAlbum?,
        ) : Place
    }

    /** 已经导出的一张；这一批结束才删，断线续传可能从头再读。 */
    private inner class Exported(
        private val content: SandboxFile,
        private val file: Path,
        private val folder: Path,
    ) : OutgoingFile by content {
        override suspend fun release() {
            files.delete(file, mustExist = false)
            if (files.metadataOrNull(folder) != null && files.list(folder).isEmpty()) files.delete(folder)
        }
    }

    /** 收齐一项才存进相册；存之前都在临时文件夹里。 */
    private inner class Inbox(
        private val album: PhotoAlbum,
        private val shown: String,
        private val folder: Path,
    ) : FileInbox {
        private val received = mutableMapOf<String, MutableList<Path>>()

        override suspend fun create(
            path: List<String>,
            modified: Long?,
        ): FileSink {
            val name = path.last()
            if (!library.accepts(name)) throw FileStoreException(FileProblem.NOT_MEDIA)
            // 相册记着文件原来的名字，所以名字要留着；各放各的文件夹，不同文件夹里的同名照片才不会撞上。
            val slot = Path(folder, received.values.sumOf { it.size }.toString())
            files.createDirectories(slot)
            val file = Path(slot, name)
            received.getOrPut(path.first()) { mutableListOf() } += file
            return SandboxSink(file, modified, system)
        }

        /** 相册里没有空文件夹。 */
        override suspend fun createFolder(path: List<String>) = Unit

        override suspend fun publish(root: String): String {
            for (file in received.remove(root).orEmpty()) library.save(file.toString(), album.id)
            return "$shown/$root"
        }

        override suspend fun close() = deleteTree(folder)
    }

    companion object {
        const val ROOT = "photos:/"

        private val MONTH = Regex("([0-9]{4})-(0[1-9]|1[0-2])")

        /** 文件名要一张张问系统，再多就要等很久；更早的从“按月份”里找。 */
        private const val MAX_LISTED = 3_000

        /** 给系统留的空间，不把手机写满。 */
        private const val RESERVED_BYTES = 200L * 1024 * 1024
    }
}

/** 应用自己的文件夹与系统相册合在一起。路径各写各的，看开头就知道是哪一边。 */
class PhotosAndFiles(
    val files: SandboxFiles,
    private val photos: PhotoFiles,
) : FileStore {
    override val context: CoroutineContext get() = files.context

    private fun at(path: String): FileStore = if (path.startsWith(PhotoFiles.ROOT)) photos else files

    override suspend fun places(): List<FilePlace> = files.places() + (photos as FileBrowser).places()

    override suspend fun list(
        path: String,
        name: String?,
    ) = at(path).list(path, name)

    override suspend fun createFolder(
        path: String,
        name: String,
    ) = at(path).createFolder(path, name)

    override suspend fun delete(
        path: String,
        names: List<String>,
    ) = at(path).delete(path, names)

    override suspend fun open(
        path: String,
        names: List<String>,
    ) = at(path).open(path, names)

    override suspend fun receive(
        into: String,
        totalBytes: Long,
    ) = at(into).receive(into, totalBytes)
}
