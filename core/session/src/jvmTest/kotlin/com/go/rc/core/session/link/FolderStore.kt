package com.go.rc.core.session.link

import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.RandomAccessFile

/** 手动联调被控端的文件：只给对方看 [root] 这一个文件夹。应用里的实现在 shared，这里够联调用就行。 */
internal class FolderStore(
    private val root: File,
) : FileStore {
    override val context = Dispatchers.IO

    override suspend fun places() =
        listOf(FilePlace("downloads", root.name, root.path), FilePlace("disk", "联调", root.path, root.usableSpace))

    override suspend fun list(
        path: String,
        name: String?,
    ): FolderListing {
        val folder = inside(if (name == null) File(path) else File(path, name))
        val items = folder.listFiles() ?: throw FileStoreException(FileProblem.NOT_FOUND)
        return FolderListing(
            folder.path,
            folder.parent.takeIf { folder != root },
            items.map {
                FileInfo(
                    it.name,
                    it.isDirectory,
                    if (it.isFile) it.length() else null,
                    it.lastModified(),
                    it.name.startsWith("."),
                )
            },
        )
    }

    override suspend fun createFolder(
        path: String,
        name: String,
    ): String {
        if (!inside(File(path, name)).mkdir()) throw FileStoreException(FileProblem.EXISTS)
        return name
    }

    override suspend fun open(
        path: String,
        names: List<String>,
    ): List<OutgoingFile> =
        names.flatMap { name ->
            val item = inside(File(path, name))
            item.walkTopDown().filter { it.isFile }.map {
                DiskItem(
                    it,
                    (listOf(name) + it.relativeTo(item).path).filter(String::isNotEmpty),
                )
            }
        }

    override suspend fun receive(
        into: String,
        totalBytes: Long,
    ): FileInbox {
        val target = inside(File(into))
        val staging = File(target, ".receiving-${System.nanoTime()}").also { it.mkdirs() }
        return object : FileInbox {
            override suspend fun create(
                path: List<String>,
                modified: Long?,
            ): FileSink {
                val file = File(staging, path.joinToString("/")).also { it.parentFile.mkdirs() }
                val output = file.outputStream()
                return object : FileSink {
                    override suspend fun write(bytes: ByteArray) = output.write(bytes)

                    override suspend fun close() = output.close()
                }
            }

            override suspend fun createFolder(path: List<String>) {
                File(staging, path.joinToString("/")).mkdirs()
            }

            override suspend fun publish(root: String): String {
                val place = generateSequence(0) { it + 1 }.map { File(target, if (it == 0) root else "$it-$root") }.first { !it.exists() }
                File(staging, root).renameTo(place)
                return place.path
            }

            override suspend fun close() {
                staging.deleteRecursively()
            }
        }
    }

    private fun inside(file: File): File =
        file.canonicalFile.also { if (!it.startsWith(root)) throw FileStoreException(FileProblem.NO_ACCESS) }

    private class DiskItem(
        private val file: File,
        segments: List<String>,
    ) : OutgoingFile {
        override val path = segments.joinToString("/")
        override val size = file.length()
        override val modified = file.lastModified()

        override suspend fun read(
            offset: Long,
            length: Int,
        ): ByteArray =
            RandomAccessFile(file, "r").use {
                it.seek(offset)
                val bytes = ByteArray(length)
                bytes.copyOf(it.read(bytes).coerceAtLeast(0))
            }

        override suspend fun close() = Unit
    }
}
