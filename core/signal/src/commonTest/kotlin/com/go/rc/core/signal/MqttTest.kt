package com.go.rc.core.signal

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 报文字节按 MQTT 3.1.1 标准文本手工列出，不用自己的编码器去验证自己的解码器。 */
class MqttTest {
    private val decoder = MqttDecoder(maxPacketBytes = 100_000)

    @Test
    fun encodesConnectAndSubscribe() {
        assertContentEquals(
            bytes(0x10, 14, 0, 4, 'M'.code, 'Q'.code, 'T'.code, 'T'.code, 4, 2, 0, 90, 0, 2, 'a'.code, 'b'.code),
            MqttEncoder.connect("ab", keepAliveSeconds = 90),
        )
        assertContentEquals(
            bytes(0x82, 10, 0, 1, 0, 1, 'x'.code, 0, 0, 1, 'y'.code, 0),
            MqttEncoder.subscribe(1, listOf("x", "y")),
        )
    }

    @Test
    fun writesLongLengthsInSevenBitGroups() {
        val packet = MqttEncoder.publish("t", ByteArray(321 - 3))
        // 标准 §2.2.3 的例子：321 = 65 + 2·128，编码为 0xC1 0x02。
        assertContentEquals(bytes(0x30, 0xC1, 0x02), packet.copyOf(3))
        assertEquals(3 + 321, packet.size)
    }

    @Test
    fun decodesServerReplies() {
        assertTrue(assertIs<MqttPacket.ConnAck>(decoder.feed(bytes(0x20, 2, 0, 0)).single()).accepted)
        assertFalse(assertIs<MqttPacket.ConnAck>(decoder.feed(bytes(0x20, 2, 0, 5)).single()).accepted, "5 为未授权")
        assertEquals(MqttPacket.SubAck(1, accepted = true), decoder.feed(bytes(0x90, 4, 0, 1, 0, 0)).single())
        assertEquals(MqttPacket.SubAck(1, accepted = false), decoder.feed(bytes(0x90, 4, 0, 1, 0, 0x80)).single())
        assertEquals(MqttPacket.PingResponse, decoder.feed(bytes(0xD0, 0)).single())
    }

    @Test
    fun joinsPacketsSplitAcrossFramesAndSplitsFramesWithSeveralPackets() {
        val first = MqttEncoder.publish("topic", ByteArray(300) { it.toByte() })
        val stream = first + bytes(0xD0, 0) + MqttEncoder.publish("t", bytes(9))
        val packets = stream.toList().chunked(7).flatMap { decoder.feed(it.toByteArray()) }
        assertEquals(3, packets.size)
        val publish = assertIs<MqttPacket.Publish>(packets[0])
        assertEquals("topic", publish.topic)
        assertContentEquals(ByteArray(300) { it.toByte() }, publish.payload)
        assertEquals(MqttPacket.PingResponse, packets[1])
        assertContentEquals(bytes(9), assertIs<MqttPacket.Publish>(packets[2]).payload)
    }

    @Test
    fun rejectsMalformedAndOversizedPackets() {
        assertFailsWith<MqttFormatException>("长度字段超过四字节") { decoder.feed(bytes(0x30, 0xFF, 0xFF, 0xFF, 0xFF, 1)) }
        assertFailsWith<MqttFormatException>("声称的长度过大") { MqttDecoder(100).feed(bytes(0x30, 0xFF, 0x7F)) }
        assertFailsWith<MqttFormatException>("主题长度越界") { MqttDecoder(100).feed(bytes(0x30, 3, 0, 50, 1)) }
        assertFailsWith<MqttFormatException>("CONNACK 太短") { MqttDecoder(100).feed(bytes(0x20, 1, 0)) }
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
