package com.go.rc.core.protocol.realtime

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RealtimeCodecTest {
    private fun roundTrip(event: RealtimeEvent) {
        val frame = RealtimeFrame(sequence = 0xBEEF, timestampMs = 0xFFFF_FFF0L, event = event)
        assertEquals(frame, RealtimeCodec.decode(RealtimeCodec.encode(frame)))
    }

    @Test
    fun everyEventTypeRoundTrips() {
        roundTrip(RealtimeEvent.PointerMove(x = 0, y = 65535, buttons = PointerButtons.LEFT or PointerButtons.MIDDLE))
        roundTrip(RealtimeEvent.PointerMoveRelative(dx = -32768, dy = 32767, buttons = 0))
        roundTrip(RealtimeEvent.PointerButtonChange(PointerButton.FORWARD, pressed = true, x = 100, y = 200))
        roundTrip(RealtimeEvent.Wheel(deltaX = -120, deltaY = 240))
        roundTrip(
            RealtimeEvent.Key(
                usage = 0x04,
                pressed = true,
                repeat = true,
                modifiers = KeyModifiers.LEFT_CTRL or KeyModifiers.CAPS_LOCK,
            ),
        )
        roundTrip(RealtimeEvent.Text("你好，Go远程 👋"))
        roundTrip(RealtimeEvent.Touch(TouchAction.CANCEL, pointerId = 9, x = 1, y = 2))
        roundTrip(RealtimeEvent.CursorPosition(x = 300, y = 400, visible = false, shapeId = 0xDEAD_BEEFL))
    }

    @Test
    fun pointerMoveHasDocumentedLittleEndianLayout() {
        val bytes =
            RealtimeCodec.encode(
                RealtimeFrame(
                    sequence = 0x0102,
                    timestampMs = 0x0A0B0C0DL,
                    event = RealtimeEvent.PointerMove(x = 0x1234, y = 0xABCD, buttons = PointerButtons.RIGHT),
                ),
            )
        assertContentEquals(
            byteArrayOf(0x01, 0x00, 0x02, 0x01, 0x0D, 0x0C, 0x0B, 0x0A, 0x34, 0x12, 0xCD.toByte(), 0xAB.toByte(), 0x02),
            bytes,
        )
    }

    @Test
    fun timestampIsTruncatedTo32Bits() {
        val frame = RealtimeFrame(1, 0x1_0000_0005L, RealtimeEvent.Wheel(0, 120))
        assertEquals(5L, RealtimeCodec.decode(RealtimeCodec.encode(frame))?.timestampMs)
    }

    @Test
    fun unknownTypeAndTruncatedFramesAreIgnored() {
        assertNull(RealtimeCodec.decode(byteArrayOf(0x7F, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3)))
        assertNull(RealtimeCodec.decode(byteArrayOf(0x01, 0, 0, 0)))
        val full = RealtimeCodec.encode(RealtimeFrame(0, 0, RealtimeEvent.PointerMove(1, 2, 0)))
        assertNull(RealtimeCodec.decode(full.copyOf(full.size - 1)))
    }

    @Test
    fun trailingBytesFromNewerVersionsAreIgnored() {
        val frame = RealtimeFrame(7, 42, RealtimeEvent.Wheel(1, -1))
        val extended = RealtimeCodec.encode(frame) + byteArrayOf(0x55, 0x66)
        assertEquals(frame, RealtimeCodec.decode(extended))
    }

    @Test
    fun invalidUtf8TextIsRejected() {
        val bytes = byteArrayOf(RealtimeCodec.TYPE_TEXT.toByte(), 0, 0, 0, 0, 0, 0, 0, 2, 0, 0xC3.toByte(), 0x28)
        assertNull(RealtimeCodec.decode(bytes))
    }

    @Test
    fun encodeRejectsOutOfRangeFields() {
        assertFailsWith<IllegalArgumentException> {
            RealtimeCodec.encode(RealtimeFrame(0, 0, RealtimeEvent.PointerMove(x = 65536, y = 0, buttons = 0)))
        }
        assertFailsWith<IllegalArgumentException> {
            RealtimeCodec.encode(RealtimeFrame(0, 0, RealtimeEvent.Text("a".repeat(RealtimeEvent.MAX_TEXT_BYTES + 1))))
        }
        assertFailsWith<IllegalArgumentException> {
            RealtimeCodec.encode(RealtimeFrame(0x10000, 0, RealtimeEvent.Wheel(0, 0)))
        }
    }
}
