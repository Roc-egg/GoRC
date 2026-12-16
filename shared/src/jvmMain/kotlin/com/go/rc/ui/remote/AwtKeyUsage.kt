package com.go.rc.ui.remote

import java.awt.event.KeyEvent

/**
 * AWT 按键 → USB HID 键盘页（0x07）用法码（docs/03 §9.3 按物理键位转发）。
 *
 * AWT 不公开扫描码，只能从虚拟键码推回物理键位；对美式布局及中文用户常用的同类布局是准确的，
 * 其他布局下个别符号键可能对应到相邻键位，后续需要时再经引擎取原始扫描码。认不出的键返回 null（不转发）。
 */
internal fun hidUsage(event: KeyEvent): Int? {
    val numpad = event.keyLocation == KeyEvent.KEY_LOCATION_NUMPAD
    val right = event.keyLocation == KeyEvent.KEY_LOCATION_RIGHT
    val code = event.keyCode
    return when (code) {
        in KeyEvent.VK_A..KeyEvent.VK_Z -> 0x04 + (code - KeyEvent.VK_A)
        in KeyEvent.VK_1..KeyEvent.VK_9 -> if (numpad) 0x59 + (code - KeyEvent.VK_1) else 0x1E + (code - KeyEvent.VK_1)
        KeyEvent.VK_0 -> if (numpad) 0x62 else 0x27
        in KeyEvent.VK_NUMPAD1..KeyEvent.VK_NUMPAD9 -> 0x59 + (code - KeyEvent.VK_NUMPAD1)
        KeyEvent.VK_NUMPAD0 -> 0x62
        KeyEvent.VK_ENTER -> if (numpad) 0x58 else 0x28
        KeyEvent.VK_ESCAPE -> 0x29
        KeyEvent.VK_BACK_SPACE -> 0x2A
        KeyEvent.VK_TAB -> 0x2B
        KeyEvent.VK_SPACE -> 0x2C
        KeyEvent.VK_MINUS -> if (numpad) 0x56 else 0x2D
        KeyEvent.VK_EQUALS -> if (numpad) 0x67 else 0x2E
        KeyEvent.VK_OPEN_BRACKET -> 0x2F
        KeyEvent.VK_CLOSE_BRACKET -> 0x30
        KeyEvent.VK_BACK_SLASH -> 0x31
        KeyEvent.VK_SEMICOLON -> 0x33
        KeyEvent.VK_QUOTE -> 0x34
        KeyEvent.VK_BACK_QUOTE -> 0x35
        KeyEvent.VK_COMMA -> 0x36
        KeyEvent.VK_PERIOD -> if (numpad) 0x63 else 0x37
        KeyEvent.VK_SLASH -> if (numpad) 0x54 else 0x38
        KeyEvent.VK_CAPS_LOCK -> 0x39
        in KeyEvent.VK_F1..KeyEvent.VK_F12 -> 0x3A + (code - KeyEvent.VK_F1)
        in KeyEvent.VK_F13..KeyEvent.VK_F24 -> 0x68 + (code - KeyEvent.VK_F13)
        KeyEvent.VK_PRINTSCREEN -> 0x46
        KeyEvent.VK_SCROLL_LOCK -> 0x47
        KeyEvent.VK_PAUSE -> 0x48
        KeyEvent.VK_INSERT, KeyEvent.VK_HELP -> 0x49
        KeyEvent.VK_HOME -> 0x4A
        KeyEvent.VK_PAGE_UP -> 0x4B
        KeyEvent.VK_DELETE -> 0x4C
        KeyEvent.VK_END -> 0x4D
        KeyEvent.VK_PAGE_DOWN -> 0x4E
        KeyEvent.VK_RIGHT, KeyEvent.VK_KP_RIGHT -> 0x4F
        KeyEvent.VK_LEFT, KeyEvent.VK_KP_LEFT -> 0x50
        KeyEvent.VK_DOWN, KeyEvent.VK_KP_DOWN -> 0x51
        KeyEvent.VK_UP, KeyEvent.VK_KP_UP -> 0x52
        KeyEvent.VK_NUM_LOCK, KeyEvent.VK_CLEAR -> 0x53
        KeyEvent.VK_DIVIDE -> 0x54
        KeyEvent.VK_MULTIPLY -> 0x55
        KeyEvent.VK_SUBTRACT -> 0x56
        KeyEvent.VK_ADD -> 0x57
        KeyEvent.VK_DECIMAL, KeyEvent.VK_SEPARATOR -> 0x63
        KeyEvent.VK_CONTEXT_MENU -> 0x65
        KeyEvent.VK_CONTROL -> if (right) USAGE_RIGHT_CTRL else USAGE_LEFT_CTRL
        KeyEvent.VK_SHIFT -> if (right) USAGE_RIGHT_SHIFT else USAGE_LEFT_SHIFT
        KeyEvent.VK_ALT -> if (right) USAGE_RIGHT_ALT else USAGE_LEFT_ALT
        KeyEvent.VK_ALT_GRAPH -> USAGE_RIGHT_ALT
        KeyEvent.VK_META, KeyEvent.VK_WINDOWS -> if (right) USAGE_RIGHT_META else USAGE_LEFT_META
        else -> null
    }
}

/** 修饰键用法码（0xE0–0xE7）对应的修饰键位（docs/03 §9.3：位序与 HID 启动键盘的修饰键字节相同）；其他键为 0。 */
internal fun modifierBit(usage: Int): Int = if (usage in USAGE_LEFT_CTRL..USAGE_RIGHT_META) 1 shl (usage - USAGE_LEFT_CTRL) else 0

internal const val USAGE_LEFT_CTRL = 0xE0
internal const val USAGE_LEFT_SHIFT = 0xE1
internal const val USAGE_LEFT_ALT = 0xE2
internal const val USAGE_LEFT_META = 0xE3
internal const val USAGE_RIGHT_CTRL = 0xE4
internal const val USAGE_RIGHT_SHIFT = 0xE5
internal const val USAGE_RIGHT_ALT = 0xE6
internal const val USAGE_RIGHT_META = 0xE7
