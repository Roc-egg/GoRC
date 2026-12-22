package com.go.rc.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import com.go.rc.controlled.GestureSegment
import com.go.rc.controlled.HidText
import com.go.rc.controlled.TouchGestures
import com.go.rc.core.protocol.realtime.KeyModifiers
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.rtc.InputInjector

/**
 * 经无障碍服务注入对方的键鼠（docs/02 §3.1、ADR-026）。
 *
 * - 左键是手指，滚轮是滑动（[TouchGestures]）；右键、后退键为“返回”，中键为“主页”。
 * - Esc 为返回，单按 Win/⌘ 为主页，Alt+Tab 为最近任务；其余按键送进当前的输入框（Android 13 起，无障碍输入法接口）：
 *   字母、数字、符号按美式布局直接上屏，⌘/Ctrl + A/C/V/X 为全选、复制、粘贴、剪切。更早的版本没有这个接口，只能点按。
 *
 * 事件来自数据通道的线程，这里全部转到自己的线程上按顺序处理，与手势的系统回调同一个线程，不需要加锁，也不受界面卡顿影响。
 */
internal class AccessibilityInjector(
    context: Context,
) : InputInjector {
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handler = Handler(HandlerThread("gorc-input").apply { start() }.looper)

    // 以下只在 handler 的线程上访问。
    private var service: ControlAccessibilityService? = null
    private var gestures = TouchGestures(::dispatch)
    private var stroke: GestureDescription.StrokeDescription? = null
    private var buttons = 0
    private var x = 0f
    private var y = 0f
    private var capsLock = false

    /** Win/⌘ 按下后还没按过别的键：抬起时算单按。 */
    private var metaAlone = false

    /** 不在这里弹系统设置：会与共享屏幕的授权弹窗撞在一起，由提示条与首页上的按钮打开。 */
    override fun hasPermission(request: Boolean): Boolean = ControlAccessibilityService.instance != null

    override fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Boolean = post { onPointer(x, y, buttons) }

    override fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Boolean =
        post {
            val (width, height) = screen()
            gestures.setBounds(width, height)
            // 滚轮向上看上面的内容，相当于手指向下拉；一格约为屏幕高度的 1/12。
            val step = height / SCROLL_NOTCHES_PER_SCREEN / WHEEL_NOTCH
            gestures.scroll(x, y, -deltaX * step, deltaY * step)
        }

    override fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Boolean = post { service -> onKey(service, usage, pressed, modifiers) }

    override fun text(text: String): Boolean =
        post { service ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                service.inputMethod?.currentInputConnection?.commitText(text, 1, null)
            }
        }

    override fun releaseAll() {
        handler.post {
            gestures.liftAll()
            buttons = 0
            metaAlone = false
            capsLock = false
        }
    }

    override fun setDisplay(displayId: Long): Boolean = displayId in 0L..1L

    private fun post(action: (ControlAccessibilityService) -> Unit): Boolean {
        val current = ControlAccessibilityService.instance ?: return false
        return handler.post {
            if (service !== current) {
                // 服务被关掉又打开：旧服务上没做完的手势不会再有回调。
                service = current
                gestures = TouchGestures(::dispatch)
                stroke = null
            }
            action(current)
        }
    }

    // ---- 指针 --------------------------------------------------------------------------------------

    private fun onPointer(
        normalizedX: Int,
        normalizedY: Int,
        next: Int,
    ) {
        val (width, height) = screen()
        gestures.setBounds(width, height)
        x = normalizedX.toFloat() / RealtimeEvent.COORDINATE_MAX * (width - 1)
        y = normalizedY.toFloat() / RealtimeEvent.COORDINATE_MAX * (height - 1)
        val pressed = next and buttons.inv()
        val released = buttons and next.inv()
        buttons = next
        val left = PointerButton.LEFT.mask
        when {
            pressed and left != 0 -> gestures.press(x, y)
            released and left != 0 -> gestures.release(x, y)
            else -> gestures.move(x, y)
        }
        when {
            pressed and (PointerButton.RIGHT.mask or PointerButton.BACK.mask) != 0 -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            pressed and PointerButton.MIDDLE.mask != 0 -> global(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    private fun dispatch(segment: GestureSegment): Boolean {
        val target = service ?: return false
        val path =
            Path().apply {
                moveTo(segment.fromX, segment.fromY)
                if (segment.fromX != segment.toX || segment.fromY != segment.toY) lineTo(segment.toX, segment.toY)
            }
        val previous = stroke
        val next =
            if (segment.starts || previous == null) {
                GestureDescription.StrokeDescription(path, 0, segment.durationMillis, segment.continues)
            } else {
                previous.continueStroke(path, 0, segment.durationMillis, segment.continues)
            }
        stroke = next.takeIf { segment.continues }
        val current = gestures
        return target.dispatchGesture(
            GestureDescription.Builder().addStroke(next).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) = current.onSegmentCompleted()

                override fun onCancelled(description: GestureDescription?) {
                    if (gestures === current) stroke = null
                    current.onSegmentCancelled()
                }
            },
            handler,
        )
    }

    private fun screen(): Pair<Int, Int> {
        val metrics = displays.getDisplay(Display.DEFAULT_DISPLAY).realMetrics()
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun global(action: Int) {
        service?.performGlobalAction(action)
    }

    // ---- 键盘 --------------------------------------------------------------------------------------

    private fun onKey(
        service: ControlAccessibilityService,
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ) {
        when (usage) {
            LEFT_META, RIGHT_META -> {
                if (!pressed && metaAlone) global(AccessibilityService.GLOBAL_ACTION_HOME)
                metaAlone = pressed
                return
            }

            in MODIFIER_KEYS -> {
                return
            }

            CAPS_LOCK -> {
                if (pressed) capsLock = !capsLock
                return
            }
        }
        metaAlone = false
        val alt = modifiers and (KeyModifiers.LEFT_ALT or KeyModifiers.RIGHT_ALT) != 0
        when {
            usage == ESCAPE -> {
                if (pressed) global(AccessibilityService.GLOBAL_ACTION_BACK)
            }

            usage == TAB && alt -> {
                if (pressed) global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                typeKey(service, usage, pressed, modifiers, alt)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun typeKey(
        service: ControlAccessibilityService,
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
        alt: Boolean,
    ) {
        // 没有正在输入的地方：方向键与回车用来移动焦点，其余没有去处。
        val connection = service.inputMethod?.currentInputConnection
        if (connection == null) {
            if (pressed) DPAD_ACTIONS[usage]?.let(::global)
            return
        }
        val shift = modifiers and (KeyModifiers.LEFT_SHIFT or KeyModifiers.RIGHT_SHIFT) != 0
        // Mac 键盘用 ⌘、Windows 键盘用 Ctrl 做快捷键，在 Android 上都是 Ctrl。
        val shortcut = modifiers and SHORTCUT_MODIFIERS != 0
        if (shortcut) {
            val action = CLIPBOARD_ACTIONS[usage]
            if (action != null) {
                if (pressed) connection.performContextMenuAction(action)
                return
            }
        } else if (!alt) {
            val character = HidText.character(usage, shift, capsLock)
            if (character != null) {
                if (pressed) connection.commitText(character.toString(), 1, null)
                return
            }
        }
        val keyCode = KEY_CODES[usage] ?: letterKeyCode(usage) ?: return
        var meta = 0
        if (shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (shortcut) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val now = SystemClock.uptimeMillis()
        connection.sendKeyEvent(KeyEvent(now, now, if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, 0, meta))
    }

    private fun letterKeyCode(usage: Int): Int? = if (usage in LETTER_A..LETTER_Z) KeyEvent.KEYCODE_A + (usage - LETTER_A) else null

    private companion object {
        const val WHEEL_NOTCH = 120f
        const val SCROLL_NOTCHES_PER_SCREEN = 12f

        const val SHORTCUT_MODIFIERS =
            KeyModifiers.LEFT_CTRL or KeyModifiers.RIGHT_CTRL or KeyModifiers.LEFT_META or KeyModifiers.RIGHT_META

        // USB HID 键盘页（0x07）用法码。
        const val LETTER_A = 0x04
        const val LETTER_Z = 0x1D
        const val ESCAPE = 0x29
        const val TAB = 0x2B
        const val CAPS_LOCK = 0x39
        const val LEFT_META = 0xE3
        const val RIGHT_META = 0xE7
        val MODIFIER_KEYS = 0xE0..0xE7

        val KEY_CODES =
            mapOf(
                0x28 to KeyEvent.KEYCODE_ENTER,
                0x58 to KeyEvent.KEYCODE_ENTER,
                0x2A to KeyEvent.KEYCODE_DEL,
                TAB to KeyEvent.KEYCODE_TAB,
                0x4A to KeyEvent.KEYCODE_MOVE_HOME,
                0x4B to KeyEvent.KEYCODE_PAGE_UP,
                0x4C to KeyEvent.KEYCODE_FORWARD_DEL,
                0x4D to KeyEvent.KEYCODE_MOVE_END,
                0x4E to KeyEvent.KEYCODE_PAGE_DOWN,
                0x4F to KeyEvent.KEYCODE_DPAD_RIGHT,
                0x50 to KeyEvent.KEYCODE_DPAD_LEFT,
                0x51 to KeyEvent.KEYCODE_DPAD_DOWN,
                0x52 to KeyEvent.KEYCODE_DPAD_UP,
            )

        val CLIPBOARD_ACTIONS =
            mapOf(
                0x04 to android.R.id.selectAll,
                0x06 to android.R.id.copy,
                0x19 to android.R.id.paste,
                0x1B to android.R.id.cut,
            )

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        val DPAD_ACTIONS =
            mapOf(
                0x28 to AccessibilityService.GLOBAL_ACTION_DPAD_CENTER,
                0x4F to AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT,
                0x50 to AccessibilityService.GLOBAL_ACTION_DPAD_LEFT,
                0x51 to AccessibilityService.GLOBAL_ACTION_DPAD_DOWN,
                0x52 to AccessibilityService.GLOBAL_ACTION_DPAD_UP,
            )
    }
}
