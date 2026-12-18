package com.go.rc.core.protocol.chunked

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AuxCodecTest {
    private fun payload(size: Int) = ByteArray(size) { (it * 7 + 3).toByte() }

    @Test
    fun headerLayoutIsLittleEndian() {
        val chunk = AuxCodec.split(AuxKind.CLIPBOARD_TEXT, transferId = 0x01020304, payload = byteArrayOf(0x41, 0x42)).single()
        // kind, flags(last), 保留 u16, transferId u32 LE, totalLength u32 LE, 数据
        assertContentEquals(byteArrayOf(2, 1, 0, 0, 4, 3, 2, 1, 2, 0, 0, 0, 0x41, 0x42), chunk)
    }

    @Test
    fun largeObjectsSplitAndReassemble() {
        val data = payload(AuxCodec.MAX_CHUNK_DATA * 2 + 5)
        val chunks = AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 7, data)
        assertEquals(3, chunks.size)
        val assembler = AuxAssembler()
        val results = chunks.map { assembler.accept(assertNotNull(AuxCodec.decode(it))) }
        assertNull(results[0])
        assertNull(results[1])
        val complete = assertNotNull(results[2])
        assertEquals(AuxKind.CLIPBOARD_TEXT.code, complete.kind)
        assertEquals(7L, complete.transferId)
        assertContentEquals(data, complete.data)
    }

    @Test
    fun emptyObjectIsOneChunk() {
        val chunks = AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 1, ByteArray(0))
        assertEquals(1, chunks.size)
        val content = assertNotNull(AuxAssembler().accept(assertNotNull(AuxCodec.decode(chunks.single())))).data
        assertEquals(0, content.size)
    }

    @Test
    fun malformedChunksAreRejected() {
        assertNull(AuxCodec.decode(ByteArray(AuxCodec.HEADER_SIZE - 1)))
        assertNull(AuxCodec.decode(ByteArray(AuxCodec.HEADER_SIZE + AuxCodec.MAX_CHUNK_DATA + 1)))
        // totalLength 超过 16 MiB。
        val oversized = AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 1, byteArrayOf(1)).single()
        oversized[11] = 0x7F
        assertNull(AuxCodec.decode(oversized))
    }

    @Test
    fun inconsistentOrTruncatedObjectsAreDropped() {
        val data = payload(AuxCodec.MAX_CHUNK_DATA + 10)
        val (first, second) = AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 9, data).map { assertNotNull(AuxCodec.decode(it)) }

        // 少了第一块：最后一块到达时长度不对。
        assertNull(AuxAssembler().accept(second))

        // 中途换了 transferId：丢弃旧对象，新对象正常拼出。
        val assembler = AuxAssembler()
        assertNull(assembler.accept(first))
        val other = assertNotNull(AuxCodec.decode(AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 10, byteArrayOf(5)).single()))
        assertContentEquals(byteArrayOf(5), assertNotNull(assembler.accept(other)).data)

        // 超过接收方上限的对象整体丢弃，之后的对象不受影响。
        val small = AuxAssembler(maxObjectSize = 4)
        AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 11, payload(8)).forEach { assertNull(small.accept(assertNotNull(AuxCodec.decode(it)))) }
        val ok = assertNotNull(AuxCodec.decode(AuxCodec.split(AuxKind.CLIPBOARD_TEXT, 12, payload(4)).single()))
        assertContentEquals(payload(4), assertNotNull(small.accept(ok)).data)
    }
}
