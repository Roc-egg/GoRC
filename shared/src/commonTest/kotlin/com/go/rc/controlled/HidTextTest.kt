package com.go.rc.controlled

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HidTextTest {
    private fun type(
        vararg usages: Int,
        shift: Boolean = false,
        capsLock: Boolean = false,
    ) = usages.map { HidText.character(it, shift, capsLock) }.joinToString("")

    @Test
    fun lettersFollowShiftAndCapsLock() {
        assertEquals("az", type(0x04, 0x1D))
        assertEquals("AZ", type(0x04, 0x1D, shift = true))
        assertEquals("AZ", type(0x04, 0x1D, capsLock = true))
        assertEquals("az", type(0x04, 0x1D, shift = true, capsLock = true))
    }

    @Test
    fun digitsAndSymbolsUseTheUsLayout() {
        assertEquals("1234567890", type(*(0x1E..0x27).toList().toIntArray()))
        assertEquals("!@#$%^&*()", type(*(0x1E..0x27).toList().toIntArray(), shift = true))
        assertEquals("-=[]\\;'`,./ ", type(0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38, 0x2C))
        assertEquals("1", type(0x1E, capsLock = true), "大写锁定只影响字母")
        assertEquals("1590", type(0x59, 0x5D, 0x61, 0x62))
    }

    @Test
    fun controlKeysAreNotText() {
        listOf(
            0x28,
            0x29,
            0x2A,
            0x2B,
            0x3A,
            0x4F,
            0x58,
            0xE0,
        ).forEach { assertNull(HidText.character(it, shift = false, capsLock = false)) }
    }
}
