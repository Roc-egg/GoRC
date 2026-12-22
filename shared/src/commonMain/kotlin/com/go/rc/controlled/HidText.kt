package com.go.rc.controlled

/**
 * USB HID 键盘页用法码 → 字符（美式布局）。Android 被控端没有“按物理键位注入、由本机布局解释”的接口：字母、数字、符号
 * 直接作为文字输入到当前输入框（ADR-026）。没有对应字符的键返回 null。
 */
object HidText {
    fun character(
        usage: Int,
        shift: Boolean,
        capsLock: Boolean,
    ): Char? =
        when (usage) {
            in LETTER_A..LETTER_Z -> {
                val letter = 'a' + (usage - LETTER_A)
                if (shift != capsLock) letter.uppercaseChar() else letter
            }

            in DIGIT_1..DIGIT_0 -> {
                (if (shift) "!@#$%^&*()" else "1234567890")[usage - DIGIT_1]
            }

            SPACE -> {
                ' '
            }

            in SYMBOLS -> {
                SYMBOLS.getValue(usage).let { if (shift) it.second else it.first }
            }

            in KEYPAD -> {
                KEYPAD.getValue(usage)
            }

            else -> {
                null
            }
        }

    private const val LETTER_A = 0x04
    private const val LETTER_Z = 0x1D
    private const val DIGIT_1 = 0x1E
    private const val DIGIT_0 = 0x27
    private const val SPACE = 0x2C

    private val SYMBOLS =
        mapOf(
            0x2D to ('-' to '_'),
            0x2E to ('=' to '+'),
            0x2F to ('[' to '{'),
            0x30 to (']' to '}'),
            0x31 to ('\\' to '|'),
            0x32 to ('#' to '~'),
            0x33 to (';' to ':'),
            0x34 to ('\'' to '"'),
            0x35 to ('`' to '~'),
            0x36 to (',' to '<'),
            0x37 to ('.' to '>'),
            0x38 to ('/' to '?'),
        )

    /** 小键盘：回车（0x58）不是字符，按按键处理。 */
    private val KEYPAD =
        mapOf(0x54 to '/', 0x55 to '*', 0x56 to '-', 0x57 to '+', 0x62 to '0', 0x63 to '.') +
            (1..9).associate { (0x58 + it) to '0' + it }
}
