package com.go.rc.core.protocol.realtime

/**
 * 实时通道的定长二进制编码（ADR-011，字节布局见 docs/03-protocol-and-security.md §9.3）。
 *
 * 所有多字节整数为小端序。帧头 8 字节：`u8 type | u8 flags | u16 sequence | u32 timestampMs`，其后是类型相关的负载。
 * 前向兼容规则：未知 type 整帧忽略；负载比已知布局长时忽略多出的字节，新版本只能在末尾追加字段。
 */
object RealtimeCodec {
    /** 帧头长度。 */
    const val HEADER_SIZE = 8

    internal const val TYPE_POINTER_MOVE = 0x01
    internal const val TYPE_POINTER_MOVE_RELATIVE = 0x02
    internal const val TYPE_POINTER_BUTTON = 0x03
    internal const val TYPE_WHEEL = 0x04
    internal const val TYPE_KEY = 0x05
    internal const val TYPE_TEXT = 0x06
    internal const val TYPE_TOUCH = 0x07
    internal const val TYPE_CURSOR_POSITION = 0x20

    private const val KEY_FLAG_PRESSED = 1 shl 0
    private const val KEY_FLAG_REPEAT = 1 shl 1

    /** 编码一帧；字段超出协议范围时抛出 [IllegalArgumentException]，这是调用方的程序错误。 */
    fun encode(frame: RealtimeFrame): ByteArray {
        require(frame.sequence in 0..0xFFFF) { "sequence 超出 u16 范围" }
        val event = frame.event
        val textBytes = (event as? RealtimeEvent.Text)?.text?.encodeToByteArray()
        val writer = LittleEndianWriter(HEADER_SIZE + payloadSize(event, textBytes))
        writer.u8(typeOf(event))
        writer.u8(0)
        writer.u16(frame.sequence)
        writer.u32(frame.timestampMs and 0xFFFF_FFFFL)
        when (event) {
            is RealtimeEvent.PointerMove -> {
                writer.coordinate(event.x)
                writer.coordinate(event.y)
                writer.u8(event.buttons)
            }

            is RealtimeEvent.PointerMoveRelative -> {
                writer.i16(event.dx)
                writer.i16(event.dy)
                writer.u8(event.buttons)
            }

            is RealtimeEvent.PointerButtonChange -> {
                writer.u8(event.button.code)
                writer.u8(if (event.pressed) 1 else 0)
                writer.coordinate(event.x)
                writer.coordinate(event.y)
            }

            is RealtimeEvent.Wheel -> {
                writer.i16(event.deltaX)
                writer.i16(event.deltaY)
            }

            is RealtimeEvent.Key -> {
                writer.u16(event.usage)
                writer.u8((if (event.pressed) KEY_FLAG_PRESSED else 0) or (if (event.repeat) KEY_FLAG_REPEAT else 0))
                writer.u8(0)
                writer.u16(event.modifiers)
            }

            is RealtimeEvent.Text -> {
                val bytes = requireNotNull(textBytes)
                require(bytes.size <= RealtimeEvent.MAX_TEXT_BYTES) { "文本超过 ${RealtimeEvent.MAX_TEXT_BYTES} 字节" }
                writer.u16(bytes.size)
                writer.bytes(bytes)
            }

            is RealtimeEvent.Touch -> {
                writer.u8(event.action.code)
                writer.u8(event.pointerId)
                writer.coordinate(event.x)
                writer.coordinate(event.y)
            }

            is RealtimeEvent.CursorPosition -> {
                writer.coordinate(event.x)
                writer.coordinate(event.y)
                writer.u8(if (event.visible) 1 else 0)
                writer.u32(event.shapeId)
            }
        }
        return writer.toByteArray()
    }

    /** 解码一帧；未知类型、长度不足或字段非法时返回 null，由调用方忽略该帧。 */
    fun decode(bytes: ByteArray): RealtimeFrame? {
        if (bytes.size < HEADER_SIZE) return null
        val reader = LittleEndianReader(bytes)
        val type = reader.u8()
        reader.u8() // flags：当前版本未定义，忽略。
        val sequence = reader.u16()
        val timestamp = reader.u32()
        val event =
            try {
                decodePayload(type, reader)
            } catch (_: TruncatedFrameException) {
                null
            } catch (_: CharacterCodingException) {
                null
            }
        return event?.let { RealtimeFrame(sequence, timestamp, it) }
    }

    private fun decodePayload(
        type: Int,
        reader: LittleEndianReader,
    ): RealtimeEvent? =
        when (type) {
            TYPE_POINTER_MOVE -> {
                RealtimeEvent.PointerMove(x = reader.u16(), y = reader.u16(), buttons = reader.u8())
            }

            TYPE_POINTER_MOVE_RELATIVE -> {
                RealtimeEvent.PointerMoveRelative(dx = reader.i16(), dy = reader.i16(), buttons = reader.u8())
            }

            TYPE_POINTER_BUTTON -> {
                val button = PointerButton.fromCode(reader.u8())
                val pressed = reader.u8() != 0
                val x = reader.u16()
                val y = reader.u16()
                button?.let { RealtimeEvent.PointerButtonChange(it, pressed, x, y) }
            }

            TYPE_WHEEL -> {
                RealtimeEvent.Wheel(deltaX = reader.i16(), deltaY = reader.i16())
            }

            TYPE_KEY -> {
                val usage = reader.u16()
                val flags = reader.u8()
                reader.u8()
                RealtimeEvent.Key(
                    usage = usage,
                    pressed = flags and KEY_FLAG_PRESSED != 0,
                    repeat = flags and KEY_FLAG_REPEAT != 0,
                    modifiers = reader.u16(),
                )
            }

            TYPE_TEXT -> {
                val length = reader.u16()
                if (length > RealtimeEvent.MAX_TEXT_BYTES) {
                    null
                } else {
                    RealtimeEvent.Text(reader.bytes(length).decodeToString(throwOnInvalidSequence = true))
                }
            }

            TYPE_TOUCH -> {
                val action = TouchAction.fromCode(reader.u8())
                val pointerId = reader.u8()
                val x = reader.u16()
                val y = reader.u16()
                action?.let { RealtimeEvent.Touch(it, pointerId, x, y) }
            }

            TYPE_CURSOR_POSITION -> {
                RealtimeEvent.CursorPosition(
                    x = reader.u16(),
                    y = reader.u16(),
                    visible = reader.u8() != 0,
                    shapeId = reader.u32(),
                )
            }

            else -> {
                null
            }
        }

    private fun typeOf(event: RealtimeEvent): Int =
        when (event) {
            is RealtimeEvent.PointerMove -> TYPE_POINTER_MOVE
            is RealtimeEvent.PointerMoveRelative -> TYPE_POINTER_MOVE_RELATIVE
            is RealtimeEvent.PointerButtonChange -> TYPE_POINTER_BUTTON
            is RealtimeEvent.Wheel -> TYPE_WHEEL
            is RealtimeEvent.Key -> TYPE_KEY
            is RealtimeEvent.Text -> TYPE_TEXT
            is RealtimeEvent.Touch -> TYPE_TOUCH
            is RealtimeEvent.CursorPosition -> TYPE_CURSOR_POSITION
        }

    private fun payloadSize(
        event: RealtimeEvent,
        textBytes: ByteArray?,
    ): Int =
        when (event) {
            is RealtimeEvent.PointerMove -> 5
            is RealtimeEvent.PointerMoveRelative -> 5
            is RealtimeEvent.PointerButtonChange -> 6
            is RealtimeEvent.Wheel -> 4
            is RealtimeEvent.Key -> 6
            is RealtimeEvent.Text -> 2 + (textBytes?.size ?: 0)
            is RealtimeEvent.Touch -> 6
            is RealtimeEvent.CursorPosition -> 9
        }

    private fun LittleEndianWriter.coordinate(value: Int) {
        require(value in 0..RealtimeEvent.COORDINATE_MAX) { "坐标必须在 0..${RealtimeEvent.COORDINATE_MAX}" }
        u16(value)
    }
}

/** 负载比当前布局短。 */
internal class TruncatedFrameException : Exception()

/** 小端序写入固定容量的字节数组。 */
internal class LittleEndianWriter(
    capacity: Int,
) {
    private val buffer = ByteArray(capacity)
    private var position = 0

    fun u8(value: Int) {
        require(value in 0..0xFF) { "u8 超出范围：$value" }
        buffer[position++] = value.toByte()
    }

    fun u16(value: Int) {
        require(value in 0..0xFFFF) { "u16 超出范围：$value" }
        buffer[position++] = value.toByte()
        buffer[position++] = (value ushr 8).toByte()
    }

    fun i16(value: Int) {
        require(value in Short.MIN_VALUE..Short.MAX_VALUE) { "i16 超出范围：$value" }
        u16(value and 0xFFFF)
    }

    fun u32(value: Long) {
        require(value in 0..0xFFFF_FFFFL) { "u32 超出范围：$value" }
        for (shift in 0 until 32 step 8) {
            buffer[position++] = (value ushr shift).toByte()
        }
    }

    fun bytes(value: ByteArray) {
        value.copyInto(buffer, position)
        position += value.size
    }

    fun toByteArray(): ByteArray = if (position == buffer.size) buffer else buffer.copyOf(position)
}

/** 小端序读取；越界时抛出 [TruncatedFrameException]。 */
internal class LittleEndianReader(
    private val buffer: ByteArray,
) {
    private var position = 0

    private fun need(count: Int) {
        if (position + count > buffer.size) throw TruncatedFrameException()
    }

    fun u8(): Int {
        need(1)
        return buffer[position++].toInt() and 0xFF
    }

    fun u16(): Int {
        need(2)
        val low = buffer[position++].toInt() and 0xFF
        val high = buffer[position++].toInt() and 0xFF
        return low or (high shl 8)
    }

    fun i16(): Int = u16().toShort().toInt()

    fun u32(): Long {
        need(4)
        var value = 0L
        for (shift in 0 until 32 step 8) {
            value = value or ((buffer[position++].toLong() and 0xFF) shl shift)
        }
        return value
    }

    fun bytes(count: Int): ByteArray {
        need(count)
        return buffer.copyOfRange(position, position + count).also { position += count }
    }
}
