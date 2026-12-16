package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SafetyNumberTest {
    @Test
    fun transcriptIsIndependentOfArgumentOrder() {
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(1, 2, 4)
        assertContentEquals(SafetyNumber.transcript(a, b), SafetyNumber.transcript(b, a))
    }

    @Test
    fun formatsSixZeroPaddedGroups() {
        val digest = ByteArray(32)
        // 第二组的 5 字节为 0x00000004D2 = 1234。
        digest[8] = 0x04
        digest[9] = 0xD2.toByte()
        assertEquals("0000 1234 0000 0000 0000 0000", SafetyNumber.format(digest))
    }

    @Test
    fun rejectsShortDigest() {
        assertFailsWith<IllegalArgumentException> { SafetyNumber.format(ByteArray(SafetyNumber.MIN_DIGEST_SIZE - 1)) }
    }
}
