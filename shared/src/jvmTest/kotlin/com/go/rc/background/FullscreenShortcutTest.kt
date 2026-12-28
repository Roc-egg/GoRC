package com.go.rc.background

import java.awt.Canvas
import java.awt.event.InputEvent.ALT_DOWN_MASK
import java.awt.event.InputEvent.CTRL_DOWN_MASK
import java.awt.event.InputEvent.META_DOWN_MASK
import java.awt.event.InputEvent.SHIFT_DOWN_MASK
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 进出全屏的快捷键：只认完整的组合，其余的都要照常发给对方。 */
class FullscreenShortcutTest {
    private fun pressed(
        modifiers: Int,
        code: Int = KeyEvent.VK_Q,
    ) = KeyEvent(Canvas(), KeyEvent.KEY_PRESSED, 0, modifiers, code, KeyEvent.CHAR_UNDEFINED)

    @Test
    fun onlyTheWholeCombinationCounts() {
        val windows = CTRL_DOWN_MASK or ALT_DOWN_MASK or SHIFT_DOWN_MASK
        val mac = CTRL_DOWN_MASK or ALT_DOWN_MASK or META_DOWN_MASK
        assertTrue(isFullscreenShortcut(pressed(windows), mac = false))
        assertTrue(isFullscreenShortcut(pressed(mac), mac = true))
        assertFalse(isFullscreenShortcut(pressed(windows), mac = true))
        assertFalse(isFullscreenShortcut(pressed(mac), mac = false))
        assertFalse(isFullscreenShortcut(pressed(CTRL_DOWN_MASK or META_DOWN_MASK), mac = true), "macOS 的锁屏")
        assertFalse(isFullscreenShortcut(pressed(windows, KeyEvent.VK_ESCAPE), mac = false))
    }
}
