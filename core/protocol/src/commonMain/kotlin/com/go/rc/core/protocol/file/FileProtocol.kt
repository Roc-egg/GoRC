package com.go.rc.core.protocol.file

import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.realtime.LittleEndianReader
import com.go.rc.core.protocol.realtime.LittleEndianWriter
import com.go.rc.core.protocol.realtime.TruncatedFrameException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

/**
 * `gorc-file` 通道上的 JSON 消息（docs/03 §9.5）：主控端浏览被控端的文件夹，把文件发过去或取回来。
 *
 * 一批文件是一条字节流：先是清单，再是各文件的内容首尾相接。[Accept.offset]、[Ack.received] 与数据块的位置
 * 都是在这条流里的位置：续传与计数只要一个数，很多小文件也能装进一块。
 */
@Serializable
sealed interface FileMessage {
    /** 主控端分配的编号（偶数），应答沿用请求的编号。 */
    val id: Long

    /** 主控端：要常用位置与磁盘。 */
    @Serializable
    @SerialName("places")
    data class Places(
        override val id: Long,
    ) : FileMessage

    @Serializable
    @SerialName("place-list")
    data class PlaceList(
        override val id: Long,
        val places: List<FilePlace>,
    ) : FileMessage

    /** 主控端：列出 [path]；有 [name] 时列出其中的这个子文件夹，路径由被控端自己拼。 */
    @Serializable
    @SerialName("list")
    data class ListFolder(
        override val id: Long,
        val path: String,
        val name: String? = null,
    ) : FileMessage

    /** 列表的一页；还有下一页时 [more] 为 true，主控端回 [More] 才接着发。 */
    @Serializable
    @SerialName("listing")
    data class Listing(
        override val id: Long,
        val path: String,
        /** 上一级；已经到顶时为 null。 */
        val parent: String? = null,
        val entries: List<FileInfo>,
        val more: Boolean = false,
        /** 文件夹里的项太多，只列了前面的。 */
        val truncated: Boolean = false,
        /** 系统相册里的位置：只放得下照片与视频，不能新建文件夹，默认新的在前。 */
        val photos: Boolean = false,
        /** 什么也放不进来。 */
        val readOnly: Boolean = false,
        /** 这里的东西删掉后去哪里（[DeleteKind.code]）；不能删、或旧版本为 null。 */
        val deletes: String? = null,
    ) : FileMessage

    @Serializable
    @SerialName("more")
    data class More(
        override val id: Long,
    ) : FileMessage

    @Serializable
    @SerialName("mkdir")
    data class CreateFolder(
        override val id: Long,
        val path: String,
        val name: String,
    ) : FileMessage

    @Serializable
    @SerialName("created")
    data class Created(
        override val id: Long,
        val name: String,
    ) : FileMessage

    /** 主控端：删除 [path] 里的 [names]，文件夹连同里面的一起。 */
    @Serializable
    @SerialName("delete")
    data class Delete(
        override val id: Long,
        val path: String,
        val names: List<String>,
    ) : FileMessage

    @Serializable
    @SerialName("deleted")
    data class Deleted(
        override val id: Long,
    ) : FileMessage

    /** 浏览、新建、删除没有成功。 */
    @Serializable
    @SerialName("failed")
    data class Failed(
        override val id: Long,
        val reason: String,
    ) : FileMessage

    /** 主控端：把 [path] 里的 [names] 发过来，被控端准备好后以同一个编号回 [Offer]。 */
    @Serializable
    @SerialName("fetch")
    data class Fetch(
        override val id: Long,
        val path: String,
        val names: List<String>,
        /** 不为 null 时取被控端那一次复制的文件（ADR-044），不看 [path] 与 [names]。 */
        val clipboard: Long? = null,
    ) : FileMessage

    /** 发送方：清单与内容都准备好了。换了连接后用同一个 [id] 再发一次表示续传。 */
    @Serializable
    @SerialName("offer")
    data class Offer(
        override val id: Long,
        /** 第一项的名字，只供显示。 */
        val name: String,
        /** 选中的有几项：一个文件夹算一项。 */
        val items: Int,
        val files: Int,
        /** 整条字节流的长度，含开头的清单。 */
        val bytes: Long,
        /** 清单的长度。 */
        val manifest: Int,
        /** 放进接收方的哪个文件夹；只有主控端能指定。 */
        val into: String? = null,
        /** 放进被控端的剪贴板（ADR-044），不看 [into]；写进剪贴板以后才算收完。 */
        val clipboard: Boolean = false,
    ) : FileMessage

    /** 接收方：准备好了，从 [offset] 开始发。 */
    @Serializable
    @SerialName("accept")
    data class Accept(
        override val id: Long,
        val offset: Long,
    ) : FileMessage

    /** 接收方：已经写进磁盘的位置。 */
    @Serializable
    @SerialName("ack")
    data class Ack(
        override val id: Long,
        val received: Long,
    ) : FileMessage

    /** 接收方：全部收完，文件已经在最终位置。 */
    @Serializable
    @SerialName("done")
    data class Done(
        override val id: Long,
    ) : FileMessage

    /** 主控端：暂停或继续一批。由被控端发出的，被控端据此停下；由主控端发出的，只为了让被控端显示得对。 */
    @Serializable
    @SerialName("pause")
    data class Pause(
        override val id: Long,
        val paused: Boolean,
    ) : FileMessage

    /** 任一方：这一批到此为止。 */
    @Serializable
    @SerialName("cancel")
    data class Cancel(
        override val id: Long,
        val reason: String,
    ) : FileMessage
}

/** 清单里的一项：[path] 用 `/` 分隔，传文件夹时带上文件夹名。来自对方，使用前要经 [SafePath] 清洗。 */
@Serializable
data class FileEntry(
    val path: String,
    val size: Long,
    /** 修改时间，Unix 毫秒。 */
    val modified: Long? = null,
    /** 空文件夹；里面有东西的文件夹由其中文件的 [path] 带出来，不单独列。 */
    val folder: Boolean = false,
)

/** 文件夹里的一项。 */
@Serializable
data class FileInfo(
    val name: String,
    val folder: Boolean = false,
    /** 文件夹没有大小。 */
    val size: Long? = null,
    /** 修改时间，Unix 毫秒；读不到时为 null。 */
    val modified: Long? = null,
    /** 系统里隐藏的；照样列出，由界面决定显不显示。 */
    val hidden: Boolean = false,
)

/** 常用位置或磁盘。[kind] 用字符串：以后加了新的种类，旧版本照样能显示、能打开（[PlaceKind.of]）。 */
@Serializable
data class FilePlace(
    val kind: String,
    val name: String,
    val path: String,
    /** 剩余空间（字节），只有磁盘给。 */
    val free: Long? = null,
)

enum class PlaceKind(
    val code: String,
) {
    HOME("home"),
    DESKTOP("desktop"),
    DOWNLOADS("downloads"),
    DOCUMENTS("documents"),
    PICTURES("pictures"),

    /** 手机的系统相册：不是文件夹，照片没有路径。 */
    PHOTOS("photos"),
    DISK("disk"),

    /** 不认识的种类：当普通文件夹显示。 */
    FOLDER("folder"),
    ;

    companion object {
        fun of(code: String): PlaceKind = entries.firstOrNull { it.code == code } ?: FOLDER
    }
}

/** 删掉的东西去哪里：确认时要说清楚找不找得回来。 */
enum class DeleteKind(
    val code: String,
) {
    /** 移到废纸篓、回收站。 */
    TRASH("trash"),

    /** 直接删掉，找不回来。 */
    FOREVER("forever"),
    ;

    companion object {
        /** 不认识的按找不回来处理，宁可多提醒一句。 */
        fun of(code: String?): DeleteKind? = code?.let { given -> entries.firstOrNull { it.code == given } ?: FOREVER }
    }
}

/** 为什么没有成功。线上用 [code]，以后加了新的原因旧版本也停得下来。 */
enum class FileProblem(
    val code: String,
) {
    CANCELED("canceled"),
    NO_SPACE("no-space"),
    READ_FAILED("read-failed"),
    WRITE_FAILED("write-failed"),
    NOT_FOUND("not-found"),

    /** 系统不允许访问。 */
    NO_ACCESS("no-access"),

    /** 新建的文件夹已经有了。 */
    EXISTS("exists"),
    TOO_MANY("too-many"),
    BUSY("busy"),

    /** 清单、数据块或请求不合规矩。 */
    INVALID("invalid"),

    /** 相册只收照片与视频。 */
    NOT_MEDIA("not-media"),

    /** 连接断了或对方一直没有回答；只在本机使用，不发给对方。 */
    INTERRUPTED("interrupted"),
    ;

    companion object {
        fun of(code: String): FileProblem = entries.firstOrNull { it.code == code } ?: CANCELED
    }
}

/** 一块数据：[offset] 为在整批字节流里的位置。 */
class FileChunk(
    val id: Long,
    val offset: Long,
    val data: ByteArray,
)

object FileProtocol {
    const val HEADER_SIZE = 12
    const val MAX_CHUNK_DATA = 16 * 1024

    const val MAX_FILES = 50_000
    const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
    const val MAX_DEPTH = 32

    /** 一页的项数：再多，键鼠就要排在这一页后面等了。 */
    const val PAGE_ENTRIES = 256
    const val MAX_LISTED = 20_000

    /** 单条 JSON 的上限，留在数据通道单条消息的上限（256 KiB）以内；勾选几千项时 [FileMessage.Fetch] 里全是名字。 */
    const val MAX_TEXT_BYTES = 192 * 1024
    private const val MAX_ID = 0xFFFF_FFFFL

    private val manifestSerializer = ListSerializer(FileEntry.serializer())

    fun encode(message: FileMessage): String = ProtocolJson.encodeToString(FileMessage.serializer(), message)

    /** 解析失败与不认识的类型返回 null，整条忽略。 */
    fun decode(text: String): FileMessage? = parse { ProtocolJson.decodeFromString(FileMessage.serializer(), text) }

    fun encodeManifest(entries: List<FileEntry>): ByteArray = ProtocolJson.encodeToString(manifestSerializer, entries).encodeToByteArray()

    /** 清单与 [offer] 对不上，或项数、路径、大小不合规矩（docs/03 §9.5）时返回 null。 */
    fun decodeManifest(
        bytes: ByteArray,
        offer: FileMessage.Offer,
    ): List<FileEntry>? {
        val entries = parse { ProtocolJson.decodeFromString(manifestSerializer, bytes.decodeToString()) } ?: return null
        if (entries.size != offer.files) return null
        var total = offer.manifest.toLong()
        for (entry in entries) {
            if (entry.size < 0 || (entry.folder && entry.size != 0L)) return null
            if (entry.path.isBlank() || entry.path.count { it == '/' } >= MAX_DEPTH) return null
            total += entry.size
            if (total < 0) return null
        }
        return entries.takeIf { total == offer.bytes }
    }

    /** 清单收到之前能查的都先查：数目与长度离谱的不必开始收。 */
    fun isAcceptable(offer: FileMessage.Offer): Boolean =
        offer.id in 0..MAX_ID && offer.files in 1..MAX_FILES && offer.items in 1..offer.files &&
            offer.manifest in 1..MAX_MANIFEST_BYTES && offer.bytes >= offer.manifest

    /** 小端序：`u32 id, u64 offset, 数据`。[length] 为 [data] 从 [start] 起的字节数。 */
    fun encodeChunk(
        id: Long,
        offset: Long,
        data: ByteArray,
        start: Int = 0,
        length: Int = data.size,
    ): ByteArray {
        require(length in 1..MAX_CHUNK_DATA) { "数据块 $length 字节" }
        require(offset >= 0) { "位置为负" }
        val writer = LittleEndianWriter(HEADER_SIZE + length)
        writer.u32(id)
        writer.u32(offset and 0xFFFF_FFFFL)
        writer.u32(offset ushr 32)
        writer.bytes(if (start == 0 && length == data.size) data else data.copyOfRange(start, start + length))
        return writer.toByteArray()
    }

    /** 头不完整、没有数据、数据超过上限或位置为负时返回 null。 */
    fun decodeChunk(bytes: ByteArray): FileChunk? {
        if (bytes.size <= HEADER_SIZE || bytes.size - HEADER_SIZE > MAX_CHUNK_DATA) return null
        return try {
            val reader = LittleEndianReader(bytes)
            val id = reader.u32()
            val offset = reader.u32() or (reader.u32() shl 32)
            if (offset < 0) null else FileChunk(id, offset, reader.bytes(bytes.size - HEADER_SIZE))
        } catch (_: TruncatedFrameException) {
            null
        }
    }

    private inline fun <T> parse(block: () -> T): T? =
        try {
            block()
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
}
