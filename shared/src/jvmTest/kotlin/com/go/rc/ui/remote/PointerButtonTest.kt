package com.go.rc.ui.remote

import com.go.rc.core.protocol.realtime.PointerButton
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PointerButtonTest {
    @Test
    fun sideButtonsDifferOnLinux() {
        // 按钮号来自 Ubuntu 22.04 + JDK 21 的实测（X11 的 6–9 号，AWT 依次报成 4–7）。
        assertEquals(PointerButton.BACK, pointerButton(4, linux = false))
        assertEquals(PointerButton.FORWARD, pointerButton(5, linux = false))
        assertEquals(PointerButton.BACK, pointerButton(6, linux = true))
        assertEquals(PointerButton.FORWARD, pointerButton(7, linux = true))
        assertNull(pointerButton(4, linux = true))
        assertNull(pointerButton(6, linux = false))
    }

    @Test
    fun horizontalScrollArrivesAsButtonsOnLinuxOnly() {
        assertEquals(-1, horizontalScroll(4, linux = true))
        assertEquals(1, horizontalScroll(5, linux = true))
        assertEquals(0, horizontalScroll(1, linux = true))
        assertEquals(0, horizontalScroll(4, linux = false))
    }
}
