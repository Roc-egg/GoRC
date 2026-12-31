package com.go.rc.files

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.FileProtocol
import com.go.rc.core.protocol.file.SafePath
import com.go.rc.core.session.link.ClipboardStore
import com.go.rc.core.session.link.FileInbox
import com.go.rc.core.session.link.FileSink
import com.go.rc.core.session.link.FileStore
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.core.session.link.FolderListing
import com.go.rc.core.session.link.OutgoingFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 桌面与 Android 的文件浏览与读写（ADR-041）。能看到什么由系统决定，这里不另设限制。
 *
 * 收文件时先写进目标文件夹里的隐藏目录，收齐才改名到最终位置：同一块盘上改名是瞬间的，用户也不会打开一个只收了一半的文件。
 */
class DiskFiles(
    private val platform: DevicePlatform,
    /** 系统允许访问文件；Android 要用户打开开关，没打开时系统只给看一部分，不如直接说明。 */
    private val allowed: () -> Boolean = { true },
    /** 收好了一项：Android 要告诉系统，相册里才看得到。 */
    private val onStored: (Path) -> Unit = {},
    /** 移到废纸篓的办法；系统没有时返回 null，删除就是直接删掉。第一次要用时才问系统。 */
    findTrash: () -> ((Path) -> Unit)? = { null },
    /** 经剪贴板收到的放在哪里（ADR-044），每次一个新的文件夹；只有桌面给。 */
    private val newClipboardFolder: (() -> Path)? = null,
    private val findPlaces: () -> List<FilePlace>,
) : FileStore {
    override val context = Dispatchers.IO
    private val trash by lazy(findTrash)

    override suspend fun places(): List<FilePlace> = onDisk { findPlaces() }

    override suspend fun list(
        path: String,
        name: String?,
    ): FolderListing =
        onDisk {
            val folder = resolve(path, name)
            val entries = mutableListOf<FileInfo>()
            var truncated = false
            Files.newDirectoryStream(folder).use { found ->
                for (item in found) {
                    if (entries.size >= FileProtocol.MAX_LISTED) {
                        truncated = true
                        break
                    }
                    describe(item)?.let { entries += it }
                }
            }
            FolderListing(
                folder.toString(),
                folder.parent?.toString(),
                entries,
                truncated,
                deletes =
                    if (trash !=
                        null
                    ) {
                        DeleteKind.TRASH
                    } else {
                        DeleteKind.FOREVER
                    },
            )
        }

    override suspend fun createFolder(
        path: String,
        name: String,
    ): String =
        onDisk {
            val folder = resolve(path).resolve(SafePath.name(name))
            displayName(Files.createDirectory(folder))
        }

    override suspend fun delete(
        path: String,
        names: List<String>,
    ) = onDisk {
        val folder = resolve(path)
        for (name in names) {
            val item = child(folder, name)
            if (!Files.exists(item, LinkOption.NOFOLLOW_LINKS)) throw FileStoreException(FileProblem.NOT_FOUND)
            trash?.invoke(item) ?: deleteForever(item)
        }
    }

    /** 链接只删它自己，不进到它指向的地方去删。 */
    private fun deleteForever(item: Path) {
        Files.walkFileTree(
            item,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult = FileVisitResult.CONTINUE.also { Files.delete(file) }

                override fun postVisitDirectory(
                    directory: Path,
                    error: IOException?,
                ): FileVisitResult {
                    error?.let { throw it }
                    Files.delete(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    override suspend fun open(
        path: String,
        names: List<String>,
    ): List<OutgoingFile> =
        onDisk {
            val folder = resolve(path)
            val found = mutableListOf<OutgoingFile>()
            for (name in names) collect(child(folder, name), found)
            found
        }

    override val clipboard: ClipboardStore? = newClipboardFolder?.let(::Clipboard)

    private inner class Clipboard(
        private val newFolder: () -> Path,
    ) : ClipboardStore {
        override suspend fun open(paths: List<String>): List<OutgoingFile> =
            onDisk {
                val found = mutableListOf<OutgoingFile>()
                val used = mutableSetOf<String>()
                for (path in paths) {
                    val item = resolve(path)
                    if (item.fileName == null) throw FileStoreException(FileProblem.INVALID) // 整个磁盘
                    // 搜索结果里可以同时选中不同文件夹里同名的几个。
                    val name = displayName(item)
                    val unique = generateSequence(0) { it + 1 }.map { if (it == 0) name else SafePath.numbered(name, it) }
                    collect(item, found, unique.first { used.add(it.lowercase()) })
                }
                found
            }

        override suspend fun receive(totalBytes: Long): FileInbox = receive(onDisk { newFolder() }.toString(), totalBytes)

        override suspend fun measure(paths: List<String>): Long? =
            onDisk {
                val until = System.nanoTime() + MEASURE_NANOS
                var bytes = 0L
                var unfinished = false
                for (path in paths) {
                    Files.walkFileTree(
                        resolve(path),
                        object : SimpleFileVisitor<Path>() {
                            override fun visitFile(
                                file: Path,
                                attributes: BasicFileAttributes,
                            ): FileVisitResult {
                                if (attributes.isRegularFile) bytes += attributes.size()
                                unfinished = System.nanoTime() > until
                                return if (unfinished) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                            }

                            override fun visitFileFailed(
                                file: Path,
                                error: IOException,
                            ) = FileVisitResult.CONTINUE
                        },
                    )
                    if (unfinished) break
                }
                bytes.takeUnless { unfinished }
            }
    }

    override suspend fun receive(
        into: String,
        totalBytes: Long,
    ): FileInbox =
        onDisk {
            val target = resolve(into)
            if (!Files.isDirectory(target)) throw FileStoreException(FileProblem.NOT_FOUND)
            removeLeftovers(target)
            if (target.freeBytes() < totalBytes) throw FileStoreException(FileProblem.NO_SPACE)
            val staging = Files.createTempDirectory(target, STAGING_PREFIX)
            receiving.add(staging)
            if (platform == DevicePlatform.WINDOWS) runCatching { Files.setAttribute(staging, "dos:hidden", true) }
            Inbox(target, staging)
        }

    /** 磁盘操作：系统给的错误换成界面说得清的原因。 */
    private suspend fun <T> onDisk(block: () -> T): T =
        withContext(Dispatchers.IO) {
            if (!allowed()) throw FileStoreException(FileProblem.NO_ACCESS)
            try {
                block()
            } catch (e: NoSuchFileException) {
                throw FileStoreException(FileProblem.NOT_FOUND, e)
            } catch (e: java.nio.file.NotDirectoryException) {
                throw FileStoreException(FileProblem.NOT_FOUND, e)
            } catch (e: InvalidPathException) {
                throw FileStoreException(FileProblem.NOT_FOUND, e)
            } catch (e: FileAlreadyExistsException) {
                throw FileStoreException(FileProblem.EXISTS, e)
            } catch (e: AccessDeniedException) {
                throw FileStoreException(FileProblem.NO_ACCESS, e)
            } catch (e: java.nio.file.FileSystemException) {
                // macOS 没有得到用户允许时是 “Operation not permitted”，不算 AccessDeniedException。
                throw FileStoreException(if (e.reason == "Operation not permitted") FileProblem.NO_ACCESS else FileProblem.READ_FAILED, e)
            }
        }

    /** 对方给的、用户输入的路径变成可以用的：必须是完整路径。 */
    private fun resolve(
        path: String,
        name: String? = null,
    ): Path {
        val folder = Path.of(path)
        if (!folder.isAbsolute) throw FileStoreException(FileProblem.NOT_FOUND)
        return (if (name == null) folder else child(folder, name)).normalize()
    }

    /** 名字只能是一级，不能借它跳到别处。 */
    private fun child(
        folder: Path,
        name: String,
    ): Path {
        val child = folder.resolve(name).normalize()
        if (child.parent != folder.normalize()) throw FileStoreException(FileProblem.INVALID)
        return child
    }

    /** 列表里的一项；打不开的、不是文件也不是文件夹的不列。链接按它指向的显示。没收完的临时目录在哪里都不显示。 */
    private fun describe(item: Path): FileInfo? =
        runCatching {
            if (item.fileName.toString().startsWith(STAGING_PREFIX)) return null
            val attributes = Files.readAttributes(item, BasicFileAttributes::class.java)
            val modified = attributes.lastModifiedTime().toMillis()
            when {
                attributes.isDirectory -> {
                    FileInfo(displayName(item), folder = true, modified = modified, hidden = item.isHidden())
                }

                attributes.isRegularFile -> {
                    FileInfo(
                        displayName(item),
                        size = attributes.size(),
                        modified = modified,
                        hidden = item.isHidden(),
                    )
                }

                else -> {
                    null
                }
            }
        }.getOrNull()

    /**
     * 展开成要发的清单。只发普通文件：文件夹里的符号链接不跟着走（可能绕出文件夹，也可能绕成圈），读不了的子文件夹跳过。
     */
    private fun collect(
        chosen: Path,
        into: MutableList<OutgoingFile>,
        rootName: String = displayName(chosen),
    ) {
        if (Files.isRegularFile(chosen)) {
            into.addWithinLimit(DiskFile(chosen, rootName, Files.readAttributes(chosen, BasicFileAttributes::class.java)))
            return
        }
        // 选中的本身可以是链接，取它指向的那个文件夹。
        val root = chosen.toRealPath()

        fun nameOf(path: Path) =
            (listOf(rootName) + root.relativize(path).filter { "$it".isNotEmpty() }.map(::displayName)).joinToString("/")
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                /** 刚走进、还没有见到内容的文件夹；走出来时还是它，就是空的。 */
                private var untouched: Path? = null

                override fun preVisitDirectory(
                    directory: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    // Windows 的目录联接看起来就是普通文件夹，其实在别处。
                    if (attributes.isOther && directory.toRealPath() != directory) return FileVisitResult.SKIP_SUBTREE
                    untouched = directory
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    if (attributes.isRegularFile) {
                        untouched = null
                        into.addWithinLimit(DiskFile(file, nameOf(file), attributes))
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    error: IOException,
                ): FileVisitResult {
                    if (file == root) throw error
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    directory: Path,
                    error: IOException?,
                ): FileVisitResult {
                    if (untouched == directory) into.addWithinLimit(EmptyFolder(nameOf(directory)))
                    untouched = null
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun MutableList<OutgoingFile>.addWithinLimit(file: OutgoingFile) {
        if (size >= FileProtocol.MAX_FILES) throw FileStoreException(FileProblem.TOO_MANY)
        add(file)
    }

    /**
     * Windows 看属性，其他系统看开头的点。macOS 的 `~/Library` 与根目录下的 `/private`、`/usr` 另有系统标记，Java 读不到，
     * 按名字认。
     */
    private fun Path.isHidden(): Boolean {
        val name = fileName.toString()
        if (platform == DevicePlatform.WINDOWS) {
            return runCatching { Files.readAttributes(this, DosFileAttributes::class.java).isHidden }.getOrDefault(false)
        }
        if (name.startsWith(".")) return true
        if (platform != DevicePlatform.MACOS) return false
        return if (parent == root) name !in MAC_VISIBLE_TOP else name == "Library" && nameCount == 3 && startsWith("/Users")
    }

    /** macOS 的文件名可能是拆开的音调（NFD），到了 Windows 上会显示成两个字符。列表与清单里用同一种写法。 */
    private fun displayName(path: Path): String {
        val name = path.fileName.toString()
        return if (platform == DevicePlatform.MACOS) Normalizer.normalize(name, Normalizer.Form.NFC) else name
    }

    /** 上次没来得及删的（断电、被强制结束）：放了一天以上的才删，不碰正在收的。 */
    private fun removeLeftovers(target: Path) {
        val before = System.currentTimeMillis() - LEFTOVER_MILLIS
        runCatching {
            Files.newDirectoryStream(target, "$STAGING_PREFIX*").use { found ->
                found
                    .filter { it !in receiving && Files.isDirectory(it) && Files.getLastModifiedTime(it).toMillis() < before }
                    .forEach(::deleteTree)
            }
        }
    }

    private inner class Inbox(
        private val target: Path,
        private val staging: Path,
    ) : FileInbox {
        override suspend fun create(
            path: List<String>,
            modified: Long?,
        ): FileSink {
            val file = locate(path)
            Files.createDirectories(file.parent)
            val output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            return Sink(file, output, modified)
        }

        override suspend fun createFolder(path: List<String>) {
            Files.createDirectories(locate(path))
        }

        private fun locate(path: List<String>): Path {
            val file = path.fold(staging) { parent, name -> parent.resolve(name) }
            // 名字已经清洗过；这里再确认一次没有跳出去，写错地方的后果太重。
            check(file.normalize().startsWith(staging) && file != staging) { "路径不在接收目录里" }
            return file
        }

        override suspend fun publish(root: String): String {
            val source = staging.resolve(root)
            var name = root
            var index = 0
            while (true) {
                try {
                    return Files.move(source, target.resolve(name)).also(onStored).toString()
                } catch (_: FileAlreadyExistsException) {
                    index += 1
                    name = SafePath.numbered(root, index)
                }
            }
        }

        override suspend fun close() {
            deleteTree(staging)
            receiving.remove(staging)
        }
    }

    private inner class Sink(
        private val file: Path,
        private val output: OutputStream,
        private val modified: Long?,
    ) : FileSink {
        override suspend fun write(bytes: ByteArray) {
            try {
                output.write(bytes)
            } catch (e: IOException) {
                val full = runCatching { file.freeBytes() <= 0 }.getOrDefault(false)
                throw FileStoreException(if (full) FileProblem.NO_SPACE else FileProblem.WRITE_FAILED, e)
            }
        }

        override suspend fun close() {
            output.close()
            markAsDownloaded(file)
            modified?.let { runCatching { Files.setLastModifiedTime(file, FileTime.fromMillis(it)) } }
        }
    }

    /** 标上“来自网络”，系统打开它时照常检查；所在的文件系统不支持（U 盘的 FAT）就算了。 */
    private fun markAsDownloaded(file: Path) {
        runCatching {
            when (platform) {
                DevicePlatform.WINDOWS -> {
                    FileOutputStream("$file:Zone.Identifier").use { it.write("[ZoneTransfer]\r\nZoneId=3\r\n".toByteArray()) }
                }

                DevicePlatform.MACOS -> {
                    val seconds = java.lang.Long.toHexString(System.currentTimeMillis() / 1000)
                    val value = "0081;$seconds;GoRC;${UUID.randomUUID().toString().uppercase()}"
                    Files
                        .getFileAttributeView(file, UserDefinedFileAttributeView::class.java)
                        .write(QUARANTINE_ATTRIBUTE, ByteBuffer.wrap(value.toByteArray()))
                }

                else -> {}
            }
        }
    }

    companion object {
        internal const val STAGING_PREFIX = ".gorc-part-"
        internal const val QUARANTINE_ATTRIBUTE = "com.apple.quarantine"
        private const val LEFTOVER_MILLIS = 24L * 60 * 60 * 1000

        /** 算大小只为了显示，不值得走遍整个磁盘。 */
        private const val MEASURE_NANOS = 1_500_000_000L

        /** macOS 根目录下访达里看得见的。 */
        private val MAC_VISIBLE_TOP = setOf("Applications", "Library", "System", "Users", "Volumes")

        /** 正在收的临时目录：传得很久的大文件不能被当成上次剩下的删掉。 */
        private val receiving: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    }
}

/** 还能写多少：给系统留一点，不把盘写满；小容量的 U 盘按比例少留。 */
private fun Path.freeBytes(): Long = toFile().let { it.usableSpace - minOf(RESERVED_BYTES, it.totalSpace / RESERVED_SHARE) }

private const val RESERVED_BYTES = 200L * 1024 * 1024
private const val RESERVED_SHARE = 50

internal fun deleteTree(root: Path) {
    if (!Files.exists(root)) return
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult = FileVisitResult.CONTINUE.also { Files.deleteIfExists(file) }

            override fun postVisitDirectory(
                directory: Path,
                error: IOException?,
            ): FileVisitResult = FileVisitResult.CONTINUE.also { Files.deleteIfExists(directory) }
        },
    )
}

private class EmptyFolder(
    override val path: String,
) : OutgoingFile {
    override val size = 0L
    override val isFolder = true

    override suspend fun read(
        offset: Long,
        length: Int,
    ) = ByteArray(0)

    override suspend fun close() = Unit
}

private class DiskFile(
    private val file: Path,
    override val path: String,
    attributes: BasicFileAttributes,
) : OutgoingFile {
    override val size: Long = attributes.size()
    override val modified: Long = attributes.lastModifiedTime().toMillis()
    private var channel: SeekableByteChannel? = null

    override suspend fun read(
        offset: Long,
        length: Int,
    ): ByteArray {
        val source = channel ?: Files.newByteChannel(file, StandardOpenOption.READ).also { channel = it }
        source.position(offset)
        val buffer = ByteBuffer.allocate(length)
        while (buffer.hasRemaining()) {
            if (source.read(buffer) < 0) break
        }
        return if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
    }

    override suspend fun close() {
        channel?.close()
        channel = null
    }
}
