package com.go.rc.core.protocol.chunked

import com.go.rc.core.protocol.realtime.LittleEndianReader
import com.go.rc.core.protocol.realtime.LittleEndianWriter
import com.go.rc.core.protocol.realtime.TruncatedFrameException

/** `gorc-aux` 上传输的对象类型（docs/03 §9.4）；数值是线协议的一部分，发布后不可修改。 */
enum class AuxKind(
    val code: Int,
) {
    CURSOR_SHAPE(1),
    CLIPBOARD_TEXT(2),

    /** PNG 或 JPEG 文件的原始字节（ADR-043）；只发给声明了 `clipboardImages` 的一方。 */
    CLIPBOARD_IMAGE(3),

    /** 剪贴板对象收到了多少（[AuxReceipt]），发送方据此限速。 */
    CLIPBOARD_RECEIVED(4),
    ;

    companion object {
        fun of(code: Int): AuxKind? = entries.firstOrNull { it.code == code }
    }
}

/** 一块（解码后）：[kind] 保留原始数值，未知类型由上层忽略。 */
class AuxChunk(
    val kind: Int,
    val last: Boolean,
    val transferId: Long,
    val totalLength: Long,
    val data: ByteArray,
)

/**
 * `gorc-aux` 分块格式（docs/03 §9.4），小端序：
 * `u8 kind, u8 flags(bit0 = 最后一块), u16 保留, u32 transferId, u32 totalLength, 数据（≤ 16 KiB）`。
 * 一个对象拆成若干块按顺序发出；通道可靠有序，接收端按 transferId 连续拼接（[AuxAssembler]）。
 */
object AuxCodec {
    const val HEADER_SIZE = 12
    const val MAX_CHUNK_DATA = 16 * 1024
    const val MAX_OBJECT_SIZE = 16 * 1024 * 1024

    private const val FLAG_LAST = 0x01

    /** 把一个对象拆成块；空对象也发一块（只有头）。 */
    fun split(
        kind: AuxKind,
        transferId: Long,
        payload: ByteArray,
    ): List<ByteArray> {
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        do {
            chunks += chunk(kind, transferId, payload, offset)
            offset += MAX_CHUNK_DATA
        } while (offset < payload.size)
        return chunks
    }

    /** 从 [offset] 起的一块，最多 [MAX_CHUNK_DATA] 字节。大对象边发边切，不必先全部切好。 */
    fun chunk(
        kind: AuxKind,
        transferId: Long,
        payload: ByteArray,
        offset: Int,
    ): ByteArray {
        require(payload.size <= MAX_OBJECT_SIZE) { "对象超过 ${MAX_OBJECT_SIZE} 字节" }
        require(transferId in 0..0xFFFF_FFFFL) { "transferId 超出 u32" }
        val end = minOf(payload.size, offset + MAX_CHUNK_DATA)
        val part = payload.copyOfRange(offset, end)
        val writer = LittleEndianWriter(HEADER_SIZE + part.size)
        writer.u8(kind.code)
        writer.u8(if (end == payload.size) FLAG_LAST else 0)
        writer.u16(0)
        writer.u32(transferId)
        writer.u32(payload.size.toLong())
        writer.bytes(part)
        return writer.toByteArray()
    }

    /** 解码一块；头不完整、数据超过块上限或总长超过对象上限时返回 null。 */
    fun decode(bytes: ByteArray): AuxChunk? {
        if (bytes.size < HEADER_SIZE || bytes.size - HEADER_SIZE > MAX_CHUNK_DATA) return null
        return try {
            val reader = LittleEndianReader(bytes)
            val kind = reader.u8()
            val flags = reader.u8()
            reader.u16() // 保留
            val transferId = reader.u32()
            val totalLength = reader.u32()
            if (totalLength > MAX_OBJECT_SIZE) return null
            AuxChunk(kind, (flags and FLAG_LAST) != 0, transferId, totalLength, reader.bytes(bytes.size - HEADER_SIZE))
        } catch (_: TruncatedFrameException) {
            null
        }
    }
}

/** 剪贴板对象 [transferId] 到现在收到了 [received] 字节：`u32 transferId, u32 received`。 */
class AuxReceipt(
    val transferId: Long,
    val received: Long,
) {
    fun encode(): ByteArray =
        LittleEndianWriter(SIZE)
            .apply {
                u32(transferId)
                u32(received)
            }.toByteArray()

    companion object {
        private const val SIZE = 8

        fun decode(bytes: ByteArray): AuxReceipt? {
            if (bytes.size < SIZE) return null
            val reader = LittleEndianReader(bytes)
            return AuxReceipt(reader.u32(), reader.u32())
        }
    }
}

/** 拼好的一个对象：[kind] 保留原始数值；光标形状的 [transferId] 就是它的 shapeId（docs/03 §9.4）。 */
class AuxObject(
    val kind: Int,
    val transferId: Long,
    val data: ByteArray,
)

/**
 * 把一个槽里的块拼回对象。通道可靠有序，同一个槽同一时间只有一个对象在传：transferId 变了就丢弃未完成的旧对象重新开始；
 * 总长前后不一致、累计超过总长或超过 [maxObjectSize]、最后一块到达时长度不对，整个对象丢弃。
 * 不是线程安全的：在一个线程（或一个协程）里使用。
 */
class AuxAssembler(
    private val maxObjectSize: Int = AuxCodec.MAX_OBJECT_SIZE,
) {
    private var transferId: Long? = null
    private var kind = 0
    private var totalLength = 0L
    private var buffer = ByteArray(0)
    private var received = 0
    private var broken = false

    /** 有一个对象只收到了一部分。 */
    val receiving: Boolean get() = transferId != null

    /** 收到一块；对象完整时返回它，否则返回 null。 */
    fun accept(chunk: AuxChunk): AuxObject? {
        if (chunk.transferId != transferId) start(chunk)
        if (!broken && (chunk.kind != kind || chunk.totalLength != totalLength || received + chunk.data.size > totalLength)) {
            broken = true
        }
        if (!broken) {
            chunk.data.copyInto(buffer, received)
            received += chunk.data.size
        }
        if (!chunk.last) return null
        val complete = !broken && received.toLong() == totalLength
        val result = if (complete) AuxObject(kind, chunk.transferId, buffer) else null
        reset()
        return result
    }

    private fun start(chunk: AuxChunk) {
        transferId = chunk.transferId
        kind = chunk.kind
        totalLength = chunk.totalLength
        received = 0
        broken = chunk.totalLength > maxObjectSize
        buffer = if (broken) ByteArray(0) else ByteArray(chunk.totalLength.toInt())
    }

    private fun reset() {
        transferId = null
        buffer = ByteArray(0)
        received = 0
        broken = false
    }
}
