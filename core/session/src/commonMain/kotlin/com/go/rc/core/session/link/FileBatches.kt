package com.go.rc.core.session.link

import com.go.rc.core.protocol.file.FileEntry
import com.go.rc.core.protocol.file.FileMessage
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.FileProtocol
import com.go.rc.core.protocol.file.SafePath
import kotlinx.coroutines.CancellationException

/**
 * 准备好要发的一批：清单在前、内容在后的一条字节流（docs/03 §9.5），[next] 从中切出一块块数据。
 * 只在 [FileTransfers] 的协程里使用。
 */
internal class OutgoingBatch(
    val id: Long,
    private val files: List<OutgoingFile>,
    items: Int,
    into: String?,
    clipboard: Boolean = false,
) {
    private val manifest = FileProtocol.encodeManifest(files.map { FileEntry(it.path, it.size, it.modified, it.isFolder) })
    val offer =
        FileMessage.Offer(
            id = id,
            name = files.first().path.substringBefore('/'),
            items = items,
            files = files.size,
            bytes = manifest.size + files.sumOf { it.size },
            manifest = manifest.size,
            into = into,
            clipboard = clipboard,
        )

    /** 已经把清单告诉对方；换了连接要再说一次。 */
    var offered = false
    var accepted = false
    var sent = 0L
    var acked = 0L
    var window = FileWindow()
        private set
    val meter = SpeedMeter()

    /** 每块发完时的位置与时刻，收到确认时算往返。 */
    val marks = ArrayDeque<Pair<Long, Long>>()

    /** 当前读到的段落：-1 为清单，之后依次是 [files]；[start] 为它在整条流里的起点。 */
    private var index = -1
    private var start = 0L
    private var block = ByteArray(0)
    private var blockAt = 0L

    /** 从 [offset] 开始发；换了连接，窗口也从头试。 */
    fun restart(offset: Long) {
        accepted = true
        sent = offset
        acked = offset
        window = FileWindow()
        marks.clear()
        block = ByteArray(0)
        blockAt = 0
        index = -1
        start = 0
    }

    /** 下一块（编好的消息与其中的数据字节数）；小文件首尾相接装进同一块。 */
    suspend fun next(): Pair<ByteArray, Int> {
        val data = ByteArray(minOf(FileProtocol.MAX_CHUNK_DATA.toLong(), offer.bytes - sent).toInt())
        var filled = 0
        while (filled < data.size) {
            val at = sent + filled
            if (at !in blockAt until blockAt + block.size) load(at)
            val from = (at - blockAt).toInt()
            val count = minOf(data.size - filled, block.size - from)
            block.copyInto(data, filled, from, from + count)
            filled += count
        }
        return FileProtocol.encodeChunk(id, sent, data) to data.size
    }

    /** 一次读一大段，省掉每 16 KiB 一次的系统调用。 */
    private suspend fun load(at: Long) {
        if (at < manifest.size) {
            block = manifest
            blockAt = 0
            return
        }
        while (at >= start + sizeOf(index)) {
            if (index >= 0) files[index].close()
            start += sizeOf(index)
            index += 1
        }
        val file = files[index]
        val offset = at - start
        block = file.read(offset, minOf(READ_BYTES.toLong(), file.size - offset).toInt())
        blockAt = at
        if (block.isEmpty()) throw FileStoreException(FileProblem.READ_FAILED)
    }

    private fun sizeOf(section: Int): Long = if (section < 0) manifest.size.toLong() else files[section].size

    suspend fun close() =
        files.forEach {
            quietly { it.close() }
            quietly { it.release() }
        }

    private companion object {
        const val READ_BYTES = 256 * 1024
    }
}

/** 正在收的一批。[wanted] 为主控端要过的名字，对方只能发这些；被控端收上传时为 null。只在 [FileTransfers] 的协程里使用。 */
internal class IncomingBatch(
    val offer: FileMessage.Offer,
    private val inbox: FileInbox,
    private val wanted: Set<String>?,
    /** 收齐后放进剪贴板（ADR-044）。 */
    val toClipboard: Boolean = false,
) {
    var received = 0L
        private set
    var acked = 0L

    /** 这条连接上已经在收；界面据此从“等待”变成“正在传”。 */
    var active = false

    /** 收到的各项放在了哪里。 */
    val published = mutableListOf<String>()
    val meter = SpeedMeter()

    private val manifest = mutableListOf<ByteArray>()
    private var entries: List<FileEntry>? = null
    private var paths: List<List<String>> = emptyList()

    /** 各项还差几个文件：一个文件夹收齐才移到最终位置。 */
    private val pending = mutableMapOf<String, Int>()
    private var index = 0
    private var inFile = 0L
    private var sink: FileSink? = null

    val complete: Boolean get() = index == entries?.size

    /** 接在已收到的后面；[data] 不会超出整批的长度。 */
    suspend fun write(data: ByteArray) {
        var from = 0
        if (received < offer.manifest) {
            from = minOf(offer.manifest - received, data.size.toLong()).toInt()
            manifest += data.copyOfRange(0, from)
            received += from
            if (received < offer.manifest) return
            readManifest()
        }
        val files = entries ?: return
        while (index < files.size) {
            val file = files[index]
            if (file.folder) {
                inbox.createFolder(paths[index])
                finishItem()
                continue
            }
            val left = file.size - inFile
            if (left > 0 && from == data.size) return
            val target = sink ?: inbox.create(paths[index], file.modified).also { sink = it }
            val count = minOf(left, (data.size - from).toLong()).toInt()
            if (count > 0) target.write(if (from == 0 && count == data.size) data else data.copyOfRange(from, from + count))
            from += count
            inFile += count
            received += count
            if (inFile == file.size) {
                sink = null
                target.close()
                finishItem()
            }
        }
    }

    private fun readManifest() {
        val whole = ByteArray(offer.manifest)
        manifest.fold(0) { at, part -> at + part.size.also { part.copyInto(whole, at) } }
        manifest.clear()
        val files = FileProtocol.decodeManifest(whole, offer) ?: throw FileStoreException(FileProblem.INVALID)
        val cleaned = files.map { SafePath.segments(it.path) }
        if (wanted != null && cleaned.any { it.first() !in wanted }) throw FileStoreException(FileProblem.INVALID)
        paths = distinctPaths(cleaned)
        paths.groupingBy { it.first() }.eachCountTo(pending)
        entries = files
    }

    private suspend fun finishItem() {
        val root = paths[index].first()
        index += 1
        inFile = 0
        val rest = pending.getValue(root) - 1
        pending[root] = rest
        if (rest == 0) published += inbox.publish(root)
    }

    suspend fun close() {
        quietly { sink?.close() }
        quietly { inbox.close() }
        sink = null
    }
}

/** 速度：约每 300 ms 更新一次，按指数平滑，数字不会跳来跳去。 */
internal class SpeedMeter {
    var bytesPerSecond = 0L
        private set
    private var at = 0L
    private var bytes = 0L

    fun restart(
        done: Long,
        now: Long,
    ) {
        at = now
        bytes = done
        bytesPerSecond = 0
    }

    /** 该更新界面时返回 true。 */
    fun update(
        done: Long,
        now: Long,
    ): Boolean {
        val elapsed = now - at
        if (elapsed < INTERVAL_MICROS) return false
        val rate = (done - bytes) * 1_000_000 / elapsed
        bytesPerSecond = if (bytesPerSecond == 0L) rate else (bytesPerSecond * 2 + rate) / 3
        at = now
        bytes = done
        return true
    }

    private companion object {
        const val INTERVAL_MICROS = 300_000L
    }
}

/** 收尾时的错误不影响结果：删不掉的临时文件由宿主下次清理。 */
private suspend fun quietly(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // 见上。
    }
}

/**
 * 同一批里不重名：清洗后变得一样的，后来的加编号。Windows 与 macOS 默认不分大小写，按不分大小写比较。
 * 文件夹整个改名，里面的文件仍在一起。
 */
internal fun distinctPaths(paths: List<List<String>>): List<List<String>> {
    val roots = mutableSetOf<String>()
    val folders = mutableMapOf<String, String>()
    val used = mutableSetOf<String>()

    fun unused(
        name: String,
        taken: (String) -> Boolean,
    ): String = if (taken(name)) generateSequence(1) { it + 1 }.map { SafePath.numbered(name, it) }.first { !taken(it) } else name

    return paths.map { path ->
        val rootTaken = { name: String -> name.lowercase() in roots }
        val root =
            if (path.size == 1) {
                unused(path[0], rootTaken).also { roots += it.lowercase() }
            } else {
                folders.getOrPut(path[0]) { unused(path[0], rootTaken).also { roots += it.lowercase() } }
            }
        if (path.size == 1) return@map listOf(root)
        val parent = listOf(root) + path.subList(1, path.size - 1)
        val prefix = parent.joinToString("/").lowercase()
        val name = unused(path.last()) { "$prefix/${it.lowercase()}" in used }
        used += "$prefix/${name.lowercase()}"
        parent + name
    }
}
