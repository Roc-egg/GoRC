package com.go.rc.core.signal

/**
 * MQTT 3.1.1（OASIS 标准）里牵线用得到的几种报文（docs/03 §5.4）：只用 QoS 0，不留存、不要遗嘱、不登录。
 * 自己写而不引入库：六端（含鸿蒙与浏览器）没有都能用的 Kotlin 实现，而这里只需要编解码几种很小的报文。
 */
internal sealed interface MqttPacket {
    /** [accepted] 为 false：服务器拒绝了连接（人数已满、不接受匿名等）。 */
    data class ConnAck(
        val accepted: Boolean,
    ) : MqttPacket

    data class SubAck(
        val packetId: Int,
        val accepted: Boolean,
    ) : MqttPacket

    class Publish(
        val topic: String,
        val payload: ByteArray,
    ) : MqttPacket

    data object PingResponse : MqttPacket

    /** 用不到的报文，跳过。 */
    data object Other : MqttPacket
}

/** 收到的字节不是合法的 MQTT，或报文大得不正常：只能断开。 */
internal class MqttFormatException(
    message: String,
) : Exception(message)

internal object MqttEncoder {
    fun connect(
        clientId: String,
        keepAliveSeconds: Int,
    ): ByteArray =
        packet(
            CONNECT,
            // 协议名、版本 4（3.1.1）、只置“清除会话”：断线期间的消息不要补发，握手早就超时了。
            string("MQTT") + byteArrayOf(PROTOCOL_LEVEL, CLEAN_SESSION) + uint16(keepAliveSeconds) + string(clientId),
        )

    fun subscribe(
        packetId: Int,
        topics: List<String>,
    ): ByteArray = packet(SUBSCRIBE, topics.fold(uint16(packetId)) { bytes, topic -> bytes + string(topic) + byteArrayOf(0) })

    fun publish(
        topic: String,
        payload: ByteArray,
    ): ByteArray = packet(PUBLISH, string(topic) + payload)

    fun pingRequest(): ByteArray = packet(PING_REQUEST, ByteArray(0))

    fun disconnect(): ByteArray = packet(DISCONNECT, ByteArray(0))

    private fun packet(
        header: Int,
        body: ByteArray,
    ): ByteArray {
        var length = body.size
        val prefix = mutableListOf(header.toByte())
        // 剩余长度：每字节 7 位，低位在前，最高位表示后面还有。
        do {
            val digit = length and 0x7F
            length = length ushr 7
            prefix += (if (length > 0) digit or 0x80 else digit).toByte()
        } while (length > 0)
        return prefix.toByteArray() + body
    }

    private fun string(text: String): ByteArray = text.encodeToByteArray().let { uint16(it.size) + it }

    private fun uint16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())

    private const val PROTOCOL_LEVEL: Byte = 4
    private const val CLEAN_SESSION: Byte = 2
    private const val CONNECT = 0x10
    private const val PUBLISH = 0x30
    private const val SUBSCRIBE = 0x82
    private const val PING_REQUEST = 0xC0
    private const val DISCONNECT = 0xE0
}

/**
 * 从 WebSocket 的二进制帧里拆出 MQTT 报文。一帧里可以有几个报文，一个报文也可以跨几帧（MQTT 3.1.1 §6.0），
 * 所以要攒着。[maxPacketBytes] 防止对方声称一个极大的长度让我们一直攒下去。
 */
internal class MqttDecoder(
    private val maxPacketBytes: Int,
) {
    private var buffer = ByteArray(0)

    fun feed(bytes: ByteArray): List<MqttPacket> {
        buffer += bytes
        val packets = mutableListOf<MqttPacket>()
        var start = 0
        while (true) {
            val end = packetEnd(start) ?: break
            packets += parse(buffer[start].toInt() and 0xFF, buffer.copyOfRange(end.bodyStart, end.end))
            start = end.end
        }
        if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
        return packets
    }

    private class Bounds(
        val bodyStart: Int,
        val end: Int,
    )

    /** 从 [start] 起的一个完整报文；还没收全时返回 null。 */
    private fun packetEnd(start: Int): Bounds? {
        var length = 0
        for (index in 0 until MAX_LENGTH_BYTES) {
            val position = start + 1 + index
            if (position >= buffer.size) return null
            val digit = buffer[position].toInt() and 0xFF
            length = length or ((digit and 0x7F) shl (7 * index))
            if (digit and 0x80 == 0) {
                if (length > maxPacketBytes) throw MqttFormatException("报文过大")
                val end = position + 1 + length
                return if (end <= buffer.size) Bounds(position + 1, end) else null
            }
        }
        throw MqttFormatException("报文长度字段不合法")
    }

    private fun parse(
        header: Int,
        body: ByteArray,
    ): MqttPacket =
        when (header ushr 4) {
            2 -> {
                if (body.size < 2) throw MqttFormatException("CONNACK 太短")
                MqttPacket.ConnAck(accepted = body[1].toInt() == 0)
            }

            3 -> {
                parsePublish(header, body)
            }

            9 -> {
                if (body.size < 3) throw MqttFormatException("SUBACK 太短")
                // 每个主题一个返回码，0x80 为失败。
                MqttPacket.SubAck(uint16(body, 0), accepted = body.drop(2).none { it.toInt() and 0x80 != 0 })
            }

            13 -> {
                MqttPacket.PingResponse
            }

            else -> {
                MqttPacket.Other
            }
        }

    private fun parsePublish(
        header: Int,
        body: ByteArray,
    ): MqttPacket {
        if (body.size < 2) throw MqttFormatException("PUBLISH 太短")
        val topicEnd = 2 + uint16(body, 0)
        // 我们只订阅 QoS 0，服务器不会用更高的级别投递；万一有，跳过两字节的报文编号。
        val payloadStart = if (header and 0x06 != 0) topicEnd + 2 else topicEnd
        if (payloadStart > body.size) throw MqttFormatException("PUBLISH 主题越界")
        return MqttPacket.Publish(body.decodeToString(2, topicEnd), body.copyOfRange(payloadStart, body.size))
    }

    private fun uint16(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private companion object {
        const val MAX_LENGTH_BYTES = 4
    }
}
