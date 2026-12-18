package com.go.rc.ui.remote

/**
 * 浏览器 `KeyboardEvent.code`（物理键位，与键盘布局、输入法无关）→ USB HID 键盘页用法码（docs/03 §9.3）。
 * 与桌面一样按物理键转发，被控端按自己的键盘布局与输入法解释。没有对应的键（媒体键等）返回 null，不转发。
 */
internal fun browserKeyUsage(code: String): Int? {
    if (code.length == 4 && code.startsWith("Key") && code[3] in 'A'..'Z') return USAGE_A + (code[3] - 'A')
    if (code.length == 6 && code.startsWith("Digit") && code[5] in '0'..'9') {
        return if (code[5] == '0') USAGE_DIGIT_0 else USAGE_DIGIT_1 + (code[5] - '1')
    }
    if (code.startsWith("F")) {
        val number = code.substring(1).toIntOrNull()
        if (number != null) {
            return when (number) {
                in 1..12 -> USAGE_F1 + number - 1
                in 13..24 -> USAGE_F13 + number - 13
                else -> null
            }
        }
    }
    if (code.startsWith("Numpad") && code.length == 7 && code[6] in '0'..'9') {
        return if (code[6] == '0') USAGE_NUMPAD_0 else USAGE_NUMPAD_1 + (code[6] - '1')
    }
    return NAMED_KEYS[code]
}

/** 修饰键在 KeyModifiers 位图里的位（左 Ctrl 起依次 8 个），普通键为 0。 */
internal fun browserModifierBit(usage: Int): Int = if (usage in USAGE_LEFT_CTRL..USAGE_RIGHT_META) 1 shl (usage - USAGE_LEFT_CTRL) else 0

internal const val USAGE_LEFT_CTRL = 0xE0
internal const val USAGE_LEFT_META = 0xE3
internal const val USAGE_RIGHT_META = 0xE7

private const val USAGE_A = 0x04
private const val USAGE_DIGIT_1 = 0x1E
private const val USAGE_DIGIT_0 = 0x27
private const val USAGE_F1 = 0x3A
private const val USAGE_F13 = 0x68
private const val USAGE_NUMPAD_1 = 0x59
private const val USAGE_NUMPAD_0 = 0x62

private val NAMED_KEYS: Map<String, Int> =
    mapOf(
        "Enter" to 0x28,
        "Escape" to 0x29,
        "Backspace" to 0x2A,
        "Tab" to 0x2B,
        "Space" to 0x2C,
        "Minus" to 0x2D,
        "Equal" to 0x2E,
        "BracketLeft" to 0x2F,
        "BracketRight" to 0x30,
        "Backslash" to 0x31,
        "IntlHash" to 0x32,
        "Semicolon" to 0x33,
        "Quote" to 0x34,
        "Backquote" to 0x35,
        "Comma" to 0x36,
        "Period" to 0x37,
        "Slash" to 0x38,
        "CapsLock" to 0x39,
        "PrintScreen" to 0x46,
        "ScrollLock" to 0x47,
        "Pause" to 0x48,
        "Insert" to 0x49,
        "Home" to 0x4A,
        "PageUp" to 0x4B,
        "Delete" to 0x4C,
        "End" to 0x4D,
        "PageDown" to 0x4E,
        "ArrowRight" to 0x4F,
        "ArrowLeft" to 0x50,
        "ArrowDown" to 0x51,
        "ArrowUp" to 0x52,
        "NumLock" to 0x53,
        "NumpadDivide" to 0x54,
        "NumpadMultiply" to 0x55,
        "NumpadSubtract" to 0x56,
        "NumpadAdd" to 0x57,
        "NumpadEnter" to 0x58,
        "NumpadDecimal" to 0x63,
        "IntlBackslash" to 0x64,
        "ContextMenu" to 0x65,
        "NumpadEqual" to 0x67,
        "IntlRo" to 0x87,
        "KanaMode" to 0x88,
        "IntlYen" to 0x89,
        "Convert" to 0x8A,
        "NonConvert" to 0x8B,
        "Lang1" to 0x90,
        "Lang2" to 0x91,
        "ControlLeft" to 0xE0,
        "ShiftLeft" to 0xE1,
        "AltLeft" to 0xE2,
        "MetaLeft" to 0xE3,
        "OSLeft" to 0xE3,
        "ControlRight" to 0xE4,
        "ShiftRight" to 0xE5,
        "AltRight" to 0xE6,
        "MetaRight" to 0xE7,
        "OSRight" to 0xE7,
    )
