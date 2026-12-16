package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessPasswordTest {
    @Test
    fun temporaryPasswordUsesOnlyUnambiguousCharacters() {
        var counter = 0
        val password = AccessPassword.generateTemporary { size -> ByteArray(size) { (counter++).toByte() } }
        assertEquals(AccessPassword.TEMPORARY_LENGTH, password.length)
        assertTrue(password.all { it in AccessPassword.TEMPORARY_ALPHABET })
    }

    @Test
    fun rejectionSamplingSkipsBiasedBytes() {
        // 31 个字符时 248..255 落在整数倍之外，必须丢弃；0xFF 全被丢弃后才用到后续的 0x00。
        val batches = ArrayDeque(listOf(ByteArray(16) { 0xFF.toByte() }, ByteArray(16) { 0 }))
        val password = AccessPassword.generateTemporary { batches.removeFirst() }
        assertEquals("2".repeat(AccessPassword.TEMPORARY_LENGTH), password)
    }

    @Test
    fun normalizeIgnoresCaseAndSpaces() {
        assertEquals("abcd2345", AccessPassword.normalizeTemporary(" ABcd 2345 "))
    }

    @Test
    fun permanentPasswordRules() {
        assertEquals(PermanentPasswordProblem.TOO_SHORT, AccessPassword.validatePermanent("ab12"))
        assertEquals(PermanentPasswordProblem.TOO_REPETITIVE, AccessPassword.validatePermanent("aaaabbbb"))
        assertEquals(PermanentPasswordProblem.DIGITS_ONLY, AccessPassword.validatePermanent("12345678"))
        assertNull(AccessPassword.validatePermanent("gorc-2026!"))
    }

    @Test
    fun lockoutDoublesAndCaps() {
        val policy = LockoutPolicy()
        assertEquals(0, policy.lockSecondsAfter(4))
        assertEquals(30, policy.lockSecondsAfter(5))
        assertEquals(60, policy.lockSecondsAfter(6))
        assertEquals(3600, policy.lockSecondsAfter(100))
    }
}
