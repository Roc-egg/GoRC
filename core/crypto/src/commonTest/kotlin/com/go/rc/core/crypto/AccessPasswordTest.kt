package com.go.rc.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertEquals(PermanentPasswordProblem.NO_LETTERS, AccessPassword.validatePermanent("12345678"))
        assertEquals(PermanentPasswordProblem.NO_LETTERS, AccessPassword.validatePermanent("1234!@#$"))
        assertEquals(PermanentPasswordProblem.UNSUPPORTED_CHARACTER, AccessPassword.validatePermanent("我的密码abcd1234"))
        for (common in listOf("password1", "Password123!", "P@ssw0rd2026", "qwerty123456", "woaini1314", "abc12345678")) {
            assertEquals(PermanentPasswordProblem.TOO_COMMON, AccessPassword.validatePermanent(common), common)
        }
        // 长得像临时密码的（去空白、不分大小写）：主控端会按临时密码去验证，永远连不上。
        assertEquals(PermanentPasswordProblem.LOOKS_TEMPORARY, AccessPassword.validatePermanent("Kx7m2p9q"))
        assertNull(AccessPassword.validatePermanent("home-2026!"))
        assertNull(AccessPassword.validatePermanent(" Kx7m2p9q4 "), "首尾空白是粘贴带上的，不算")
    }

    @Test
    fun tellsTemporaryFromPermanent() {
        assertTrue(AccessPassword.isTemporary(" ABcd 2345 "))
        assertFalse(AccessPassword.isTemporary("abcd234"), "少一位")
        assertFalse(AccessPassword.isTemporary("abcd234o"), "临时密码里没有 o")
        assertContentEquals("abcd2345".encodeToByteArray(), AccessPassword.toBytes("ABCD 2345"))
        assertContentEquals("My home 2026".encodeToByteArray(), AccessPassword.toBytes(" My home 2026\n"), "固定密码区分大小写，只去掉首尾空白")
    }

    @Test
    fun manyFailuresFromDifferentDevicesPausePasswords() {
        var now = 0L
        val tracker = LockoutTracker(nowMillis = { now })
        val sources = generateSequence(0) { it + 1 }.map { byteArrayOf((it shr 8).toByte(), it.toByte()) }.iterator()

        fun fail(times: Int): Boolean = (1..times).map { tracker.recordGlobalFailure() }.last()

        assertFalse(fail(19))
        assertEquals(0, tracker.remainingLockSeconds(sources.next()))
        assertTrue(fail(1), "第 20 次触发")
        assertEquals(600, tracker.remainingLockSeconds(sources.next()), "没有失败过的设备也要等")
        now += 600_000
        assertEquals(0, tracker.remainingPauseSeconds())
        assertTrue(fail(20))
        assertEquals(1200, tracker.remainingPauseSeconds(), "接着猜就翻倍")
        // 过了一天没有人再猜，重新从 10 分钟算起。
        now += 1_200_000L + 24 * 3600_000L
        assertTrue(fail(20))
        assertEquals(600, tracker.remainingPauseSeconds())
        assertEquals(6 * 3600, GlobalLockoutPolicy().pauseSeconds(40))
    }

    @Test
    fun occasionalMistakesDoNotPause() {
        var now = 0L
        val tracker = LockoutTracker(nowMillis = { now })
        repeat(100) {
            assertFalse(tracker.recordGlobalFailure())
            now += 33_000 // 10 分钟里不到 20 次
        }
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
