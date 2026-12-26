package com.go.rc.ui.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.core.protocol.realtime.KeyModifiers
import com.go.rc.core.session.link.InputSender
import com.go.rc.ui.components.IconAction
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.ic_back
import gorc.shared.generated.resources.ic_home
import gorc.shared.generated.resources.ic_recents
import gorc.shared.generated.resources.remote_nav_back
import gorc.shared.generated.resources.remote_nav_home
import gorc.shared.generated.resources.remote_nav_recents
import org.jetbrains.compose.resources.stringResource

/**
 * 软键盘（docs/01 §8.2 的“键盘”按钮）：一个看不见的输入框承接系统输入法，把上屏的文字经 `Text` 帧发给被控端，
 * 退格、回车按物理键发送。输入法正在拼写（有组合区）时不发，上屏后才发，中文输入法也能用。
 *
 * 输入框开头留着两个空格：系统在空输入框上按退格不会通知应用，留着内容才收得到。
 * [showRequests] 每加 1 弹出一次键盘（用户可能已用系统手势收起，所以按钮每次都是“弹出”而不是开关）。
 */
@Composable
internal fun RemoteKeyboard(
    input: InputSender,
    showRequests: Int,
) {
    var value by remember { mutableStateOf(sentinelValue()) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(showRequests) {
        if (showRequests > 0) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    // 离开画面页时收起键盘，焦点还给页面。
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    var committed by remember { mutableStateOf(SENTINEL) }
    BasicTextField(
        value = value,
        onValueChange = { next ->
            // 只看已上屏的部分（去掉输入法的组合区），与上一次比较：多出来的发文字，少了的按退格。
            // 不在每次输入后清空输入框：输入法连续送字时清空会与它自己的状态赛跑，导致重复发送。
            val nextCommitted = next.composition?.let { next.text.removeRange(it.start, it.end) } ?: next.text
            val prefix = committed.commonPrefixWith(nextCommitted).length
            repeat(committed.length - prefix) { input.combo(KEY_BACKSPACE) }
            sendTyped(input, nextCommitted.substring(prefix))
            committed = nextCommitted
            value = next
            // 退格删到了占位空格（再按退格就收不到了）或攒得太长时，空闲（没有组合区）时重置。
            if (next.composition == null && (nextCommitted.length < SENTINEL.length || nextCommitted.length > MAX_BUFFER)) {
                value = sentinelValue()
                committed = SENTINEL
            }
        },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Text),
        modifier =
            Modifier
                .size(1.dp)
                .alpha(0f)
                .focusRequester(focus),
    )
}

private fun sendTyped(
    input: InputSender,
    typed: String,
) {
    if (typed.isEmpty()) return
    // 回车按物理键发（对方的程序把它当“确认”）；其余文字原样上屏。
    typed.split('\n').forEachIndexed { index, part ->
        if (index > 0) input.combo(KEY_ENTER)
        if (part.isNotEmpty()) input.text(part)
    }
}

private const val SENTINEL = "  "

/** 输入框里攒的文字上限：超过就在空闲时清空，免得越来越长。 */
private const val MAX_BUFFER = 256

private fun sentinelValue() = TextFieldValue(SENTINEL, selection = TextRange(SENTINEL.length))

/** 特殊按键菜单（docs/01 §8.2）：系统组合键与输入法打不出来的功能键。放在按钮所在的 Box 里，菜单贴着按钮弹出。 */
@Composable
internal fun SpecialKeysMenu(
    input: InputSender,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        SPECIAL_KEY_GROUPS.forEachIndexed { index, group ->
            if (index > 0) HorizontalDivider()
            group.forEach { key ->
                DropdownMenuItem(
                    text = { Text(key.label) },
                    onClick = {
                        input.combo(*key.usages)
                        onDismiss()
                    },
                )
            }
        }
    }
}

/** 控制 Android 时的系统导航：发键盘上对应的键，被控端把它们换成系统操作（docs/02 §3.1）。 */
@Composable
internal fun AndroidNavigationButtons(
    input: InputSender,
    size: Dp = 36.dp,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    IconAction(Res.drawable.ic_back, stringResource(Res.string.remote_nav_back), { input.androidBack() }, size = size, tint = tint)
    IconAction(Res.drawable.ic_home, stringResource(Res.string.remote_nav_home), { input.combo(KEY_LEFT_META) }, size = size, tint = tint)
    IconAction(
        Res.drawable.ic_recents,
        stringResource(Res.string.remote_nav_recents),
        { input.combo(KEY_LEFT_ALT, KEY_TAB) },
        size = size,
        tint = tint,
    )
}

/** 控制 Android 时替对方按“返回”。 */
internal fun InputSender.androidBack() = combo(KEY_ESCAPE)

/** 依次按下 [usages]（修饰键在前），再倒序抬起；修饰键位图随之更新（docs/03 §9.3 的 `Key.modifiers`）。 */
internal fun InputSender.combo(vararg usages: Int) {
    var modifiers = 0
    for (usage in usages) {
        modifiers = modifiers or touchModifierBit(usage)
        key(usage, pressed = true, repeat = false, modifiers = modifiers)
    }
    for (usage in usages.reversed()) {
        modifiers = modifiers and touchModifierBit(usage).inv()
        key(usage, pressed = false, repeat = false, modifiers = modifiers)
    }
}

private fun touchModifierBit(usage: Int): Int =
    when (usage) {
        KEY_LEFT_CTRL -> KeyModifiers.LEFT_CTRL
        KEY_LEFT_SHIFT -> KeyModifiers.LEFT_SHIFT
        KEY_LEFT_ALT -> KeyModifiers.LEFT_ALT
        KEY_LEFT_META -> KeyModifiers.LEFT_META
        else -> 0
    }

private class SpecialKey(
    val label: String,
    vararg val usages: Int,
)

// USB HID 键盘页（0x07）用法码。
private const val KEY_A = 0x04
private const val KEY_C = 0x06
private const val KEY_V = 0x19
private const val KEY_X = 0x1B
private const val KEY_Z = 0x1D
private const val KEY_ENTER = 0x28
private const val KEY_ESCAPE = 0x29
private const val KEY_BACKSPACE = 0x2A
private const val KEY_TAB = 0x2B
private const val KEY_F1 = 0x3A
private const val KEY_HOME = 0x4A
private const val KEY_PAGE_UP = 0x4B
private const val KEY_DELETE = 0x4C
private const val KEY_END = 0x4D
private const val KEY_PAGE_DOWN = 0x4E
private const val KEY_RIGHT = 0x4F
private const val KEY_LEFT = 0x50
private const val KEY_DOWN = 0x51
private const val KEY_UP = 0x52
private const val KEY_LEFT_CTRL = 0xE0
private const val KEY_LEFT_SHIFT = 0xE1
private const val KEY_LEFT_ALT = 0xE2
private const val KEY_LEFT_META = 0xE3

/** 按键名用通用写法，中英文界面相同。Ctrl 组合用于 Windows，⌘ 组合用于 macOS。 */
private val SPECIAL_KEY_GROUPS: List<List<SpecialKey>> =
    listOf(
        listOf(
            SpecialKey("Ctrl+Alt+Del", KEY_LEFT_CTRL, KEY_LEFT_ALT, KEY_DELETE),
            SpecialKey("Alt+Tab", KEY_LEFT_ALT, KEY_TAB),
            SpecialKey("Win / ⌘", KEY_LEFT_META),
            SpecialKey("⌘+Tab", KEY_LEFT_META, KEY_TAB),
        ),
        listOf(
            SpecialKey("Esc", KEY_ESCAPE),
            SpecialKey("Tab", KEY_TAB),
            SpecialKey("Enter", KEY_ENTER),
            SpecialKey("Backspace", KEY_BACKSPACE),
            SpecialKey("Delete", KEY_DELETE),
        ),
        listOf(
            SpecialKey("↑", KEY_UP),
            SpecialKey("↓", KEY_DOWN),
            SpecialKey("←", KEY_LEFT),
            SpecialKey("→", KEY_RIGHT),
            SpecialKey("Home", KEY_HOME),
            SpecialKey("End", KEY_END),
            SpecialKey("Page Up", KEY_PAGE_UP),
            SpecialKey("Page Down", KEY_PAGE_DOWN),
        ),
        listOf(
            SpecialKey("Ctrl+C", KEY_LEFT_CTRL, KEY_C),
            SpecialKey("Ctrl+V", KEY_LEFT_CTRL, KEY_V),
            SpecialKey("Ctrl+X", KEY_LEFT_CTRL, KEY_X),
            SpecialKey("Ctrl+Z", KEY_LEFT_CTRL, KEY_Z),
            SpecialKey("Ctrl+A", KEY_LEFT_CTRL, KEY_A),
            SpecialKey("⌘C", KEY_LEFT_META, KEY_C),
            SpecialKey("⌘V", KEY_LEFT_META, KEY_V),
            SpecialKey("⌘Z", KEY_LEFT_META, KEY_Z),
        ),
        (0 until 12).map { SpecialKey("F${it + 1}", KEY_F1 + it) },
    )
