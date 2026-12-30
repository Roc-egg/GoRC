package com.go.rc.files

import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.FileProtocol
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.protocol.file.SafePath
import com.go.rc.core.session.link.FileInbox
import com.go.rc.core.session.link.FileSink
import com.go.rc.core.session.link.FileStore
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.FolderListing
import com.go.rc.core.session.link.OutgoingFile
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** kotlinx-io 里没有、要问系统的几件事。 */
interface SandboxSystem {
    /** 修改时间，Unix 毫秒。 */
    fun modifiedMillis(path: String): Long?

    fun setModifiedMillis(
        path: String,
        millis: Long,
    )

    /** 还能写多少字节；问不到时为 null。 */
    fun freeBytes(path: String): Long?
}

/**
 * 只能读写自己文件夹的平台（iOS、鸿蒙）的文件浏览与读写（ADR-041）。界面与对方看到的路径从 `/` 开始，对应 [root] 那个文件夹：
 * 真实路径又长又没有意义，也不必让对方知道。[root] 返回 null 表示用户还没有允许。[name] 为这个文件夹在系统文件管理器里的名字。
 */
class SandboxFiles(
    override val context: CoroutineContext,
    private val name: String,
    private val system: SandboxSystem,
    private val root: () -> String?,
) : FileStore {
    private val files = SystemFileSystem

    override suspend fun places(): List<FilePlace> = onDisk { listOf(FilePlace(PlaceKind.FOLDER.code, name, "/")) }

    override suspend fun list(
        path: String,
        name: String?,
    ): FolderListing =
        onDisk {
            val here = segments(path) + listOfNotNull(name?.let(::single))
            val folder = real(here)
            if (files.metadataOrNull(folder)?.isDirectory != true) throw FileStoreException(FileProblem.NOT_FOUND)
            val found = files.list(folder).filterNot { it.name.startsWith(STAGING_PREFIX) }
            FolderListing(
                virtual(here),
                if (here.isEmpty()) null else virtual(here.dropLast(1)),
                found.take(FileProtocol.MAX_LISTED).mapNotNull(::describe),
                truncated = found.size > FileProtocol.MAX_LISTED,
                deletes = DeleteKind.FOREVER,
            )
        }

    override suspend fun createFolder(
        path: String,
        name: String,
    ): String =
        onDisk {
            val folder = Path(real(segments(path)), SafePath.name(name))
            if (files.exists(folder)) throw FileStoreException(FileProblem.EXISTS)
            files.createDirectories(folder)
            folder.name
        }

    override suspend fun delete(
        path: String,
        names: List<String>,
    ) = onDisk {
        val folder = real(segments(path))
        for (name in names) {
            val item = Path(folder, single(name))
            if (!files.exists(item)) throw FileStoreException(FileProblem.NOT_FOUND)
            deleteItem(item)
        }
    }

    /** 链接只删它自己。kotlinx-io 分不出链接，按“真实位置不在这个文件夹里”来认。 */
    private fun deleteItem(item: Path) {
        val parent = item.parent
        val inPlace = parent != null && files.resolve(item) == Path(files.resolve(parent), item.name)
        if (inPlace && files.metadataOrNull(item)?.isDirectory == true) files.list(item).forEach(::deleteItem)
        files.delete(item)
    }

    override suspend fun open(
        path: String,
        names: List<String>,
    ): List<OutgoingFile> =
        onDisk {
            val folder = real(segments(path))
            buildList { for (name in names) collect(Path(folder, single(name)), name, this) }
        }

    override suspend fun receive(
        into: String,
        totalBytes: Long,
    ): FileInbox =
        onDisk {
            val target = real(segments(into))
            if (files.metadataOrNull(target)?.isDirectory != true) throw FileStoreException(FileProblem.NOT_FOUND)
            val free = system.freeBytes(target.toString())
            if (free != null && free - RESERVED_BYTES < totalBytes) throw FileStoreException(FileProblem.NO_SPACE)
            removeLeftovers(target)
            val staging = Path(target, STAGING_PREFIX + Random.nextLong().toULong().toString(36))
            files.createDirectories(staging, mustCreate = true)
            receiving += staging.toString()
            Inbox(target, virtual(segments(into)), staging)
        }

    /** 把系统选择器给的文件放进 [folder]（界面上的路径），重名时加编号。移动不了（不在同一块盘上）就复制。 */
    suspend fun adopt(
        source: String,
        folder: String,
    ) = onDisk {
        val from = Path(source)
        val target = unused(real(segments(folder)), SafePath.name(from.name))
        try {
            files.atomicMove(from, target)
        } catch (_: IOException) {
            files.source(from).buffered().use { input -> files.sink(target).buffered().use { it.transferFrom(input) } }
        }
    }

    /** 界面上的路径 [folder] 对应的真实位置。 */
    fun realPath(folder: String): String = real(segments(folder)).toString()

    private fun segments(path: String): List<String> {
        if (!path.startsWith('/')) throw FileStoreException(FileProblem.NOT_FOUND)
        return path.split('/').filter { it.isNotEmpty() }.map(::single)
    }

    /** 名字只能是一级，不能借它跳出这个文件夹。 */
    private fun single(name: String): String {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name) throw FileStoreException(FileProblem.INVALID)
        return name
    }

    private fun virtual(segments: List<String>) = "/" + segments.joinToString("/")

    private fun real(segments: List<String>): Path {
        val base = root() ?: throw FileStoreException(FileProblem.NO_ACCESS)
        return if (segments.isEmpty()) Path(base) else Path(base, *segments.toTypedArray())
    }

    private fun describe(item: Path): FileInfo? {
        val metadata = files.metadataOrNull(item) ?: return null
        val modified = system.modifiedMillis(item.toString())
        val hidden = item.name.startsWith(".")
        return when {
            metadata.isDirectory -> FileInfo(item.name, folder = true, modified = modified, hidden = hidden)
            metadata.isRegularFile -> FileInfo(item.name, size = metadata.size, modified = modified, hidden = hidden)
            else -> null
        }
    }

    private fun collect(
        item: Path,
        name: String,
        into: MutableList<OutgoingFile>,
    ) {
        val metadata = files.metadataOrNull(item) ?: throw FileStoreException(FileProblem.NOT_FOUND)
        if (into.size >= FileProtocol.MAX_FILES) throw FileStoreException(FileProblem.TOO_MANY)
        if (metadata.isRegularFile) {
            into += SandboxFile(item, name, metadata.size, system.modifiedMillis(item.toString()))
            return
        }
        if (!metadata.isDirectory) return
        val before = into.size
        for (child in files.list(item)) if (!child.name.startsWith(STAGING_PREFIX)) collect(child, "$name/${child.name}", into)
        if (into.size == before) into += SandboxFile(item, name, 0, null, isFolder = true)
    }

    private fun unused(
        folder: Path,
        name: String,
    ): Path =
        generateSequence(0) { it + 1 }
            .map { Path(folder, if (it == 0) name else SafePath.numbered(name, it)) }
            .first { !files.exists(it) }

    /** 上次没来得及删的（应用被系统结束）。应用只有一个进程，不在收的就是没用的。 */
    private fun removeLeftovers(target: Path) {
        files.list(target).filter { it.name.startsWith(STAGING_PREFIX) && it.toString() !in receiving }.forEach(::deleteTree)
    }

    private fun deleteTree(path: Path) {
        if (files.metadataOrNull(path)?.isDirectory == true) files.list(path).forEach(::deleteTree)
        files.delete(path, mustExist = false)
    }

    private suspend fun <T> onDisk(block: () -> T): T = withContext(context) { storing(block) }

    private inner class Inbox(
        private val target: Path,
        private val shown: String,
        private val staging: Path,
    ) : FileInbox {
        override suspend fun create(
            path: List<String>,
            modified: Long?,
        ): FileSink {
            val file = locate(path)
            file.parent?.let { files.createDirectories(it) }
            return SandboxSink(file, modified, system)
        }

        override suspend fun createFolder(path: List<String>) = files.createDirectories(locate(path))

        private fun locate(path: List<String>): Path {
            // 名字已经清洗过；这里再确认一次没有跳出去，写错地方的后果太重。
            check(path.isNotEmpty() && path.none { it.isEmpty() || it == "." || it == ".." || '/' in it }) { "路径不在接收目录里" }
            return Path(staging, *path.toTypedArray())
        }

        override suspend fun publish(root: String): String {
            val place = unused(target, root)
            files.atomicMove(Path(staging, root), place)
            return "${shown.trimEnd('/')}/${place.name}"
        }

        override suspend fun close() {
            deleteTree(staging)
            receiving -= staging.toString()
        }
    }

    private companion object {
        const val STAGING_PREFIX = ".gorc-part-"

        /** 给系统留的空间，不把手机写满。 */
        const val RESERVED_BYTES = 200L * 1024 * 1024
        val receiving = mutableSetOf<String>()
    }
}

/** 把 kotlinx-io 的异常换成约定的那一种。 */
internal inline fun <T> storing(block: () -> T): T =
    try {
        block()
    } catch (e: FileNotFoundException) {
        throw FileStoreException(FileProblem.NOT_FOUND, e)
    } catch (e: IOException) {
        throw FileStoreException(FileProblem.READ_FAILED, e)
    }

internal class SandboxSink(
    private val file: Path,
    private val modified: Long?,
    private val system: SandboxSystem,
) : FileSink {
    private val output = SystemFileSystem.sink(file).buffered()

    override suspend fun write(bytes: ByteArray) {
        output.write(bytes)
        // 确认给对方的必须真的写下去了，不能还攒在内存里。
        output.flush()
    }

    override suspend fun close() {
        output.close()
        modified?.let { system.setModifiedMillis(file.toString(), it) }
    }
}

internal class SandboxFile(
    private val file: Path,
    override val path: String,
    override val size: Long,
    override val modified: Long?,
    override val isFolder: Boolean = false,
) : OutgoingFile {
    private var source: Source? = null
    private var position = 0L

    /** 总是接着往下读；换了连接从断点继续时重新打开，跳到那个位置。 */
    override suspend fun read(
        offset: Long,
        length: Int,
    ): ByteArray {
        if (source == null || offset != position) {
            source?.close()
            source = SystemFileSystem.source(file).buffered().also { it.skip(offset) }
            position = offset
        }
        val buffer = Buffer()
        while (buffer.size < length) {
            if (checkNotNull(source).readAtMostTo(buffer, length - buffer.size) < 0) break
        }
        return buffer.readByteArray().also { position += it.size }
    }

    override suspend fun close() {
        source?.close()
        source = null
        position = 0
    }
}
