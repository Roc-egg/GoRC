package com.go.rc.ui.remote

import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.session.link.InputSender
import java.awt.Component
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.KeyEvent
import java.awt.event.KeyListener
import java.awt.event.MouseEvent
import java.awt.event.MouseListener
import java.awt.event.MouseMotionListener
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 桌面主控端：把画面区域上的 AWT 键鼠事件转成实时输入帧发给被控端（ADR-023 P3，docs/03 §9.3）。
 *
 * - 坐标按画面在区域内等比居中（与引擎图层的 resizeAspect 一致）后的实际位置换算，黑边上的位置贴到画面边缘；
 * - 按键按物理键位（HID 用法码）转发，被控端按自己的键盘布局解释；画面区域关闭了输入法，中文由被控端的输入法输入；
 * - 失去焦点、换会话时抬起所有按着的键和按钮，避免被控端按键“卡住”。
 *
 * 所有回调与属性都在 AWT 事件线程上（Compose Desktop 的组合也在这条线程），不需要同步。
 */
internal class RemoteInputForwarder(
    private val component: Component,
) : MouseListener,
    MouseMotionListener,
    MouseWheelListener,
    KeyListener,
    FocusListener {
    var sender: InputSender? = null
        set(value) {
            if (field === value) return
            releaseAll()
            field = value
        }

    /** 远端画面的像素尺寸；未知（还没有解码出画面）时不发送指针事件。 */
    var videoWidth: Int = 0
    var videoHeight: Int = 0

    private var buttons = 0
    private var x = 0
    private var y = 0
    private var modifiers = 0
    private val heldKeys = LinkedHashSet<Int>()
    private var wheelRemainderX = 0.0
    private var wheelRemainderY = 0.0

    override fun mouseMoved(event: MouseEvent) = move(event)

    override fun mouseDragged(event: MouseEvent) = move(event)

    override fun mousePressed(event: MouseEvent) {
        component.requestFocusInWindow()
        val sender = sender ?: return
        val sideways = horizontalScroll(event.button, linux)
        if (sideways != 0) {
            sender.wheel(sideways * WHEEL_DELTA.toInt(), 0)
            event.consume()
            return
        }
        val button = pointerButton(event.button, linux) ?: return
        if (!locate(event)) return
        buttons = buttons or button.mask
        sender.pointerButton(button, pressed = true, x, y)
        event.consume()
    }

    override fun mouseReleased(event: MouseEvent) {
        val sender = sender ?: return
        val button = pointerButton(event.button, linux) ?: return
        if (buttons and button.mask == 0) return
        locate(event)
        buttons = buttons and button.mask.inv()
        sender.pointerButton(button, pressed = false, x, y)
        event.consume()
    }

    override fun mouseClicked(event: MouseEvent) = Unit

    override fun mouseEntered(event: MouseEvent) = Unit

    override fun mouseExited(event: MouseEvent) = Unit

    override fun mouseWheelMoved(event: MouseWheelEvent) {
        val sender = sender ?: return
        // AWT 的旋转量向用户方向为正，协议向上为正；macOS 触控板的横向滚动以带 Shift 的滚轮事件送达。
        val notches = event.preciseWheelRotation * WHEEL_DELTA
        if (event.isShiftDown) wheelRemainderX += notches else wheelRemainderY -= notches
        val deltaX = wheelRemainderX.toInt()
        val deltaY = wheelRemainderY.toInt()
        wheelRemainderX -= deltaX
        wheelRemainderY -= deltaY
        sender.wheel(deltaX, deltaY)
        event.consume()
    }

    override fun keyPressed(event: KeyEvent) {
        val sender = sender ?: return
        val usage = hidUsage(event) ?: return
        event.consume()
        val repeat = !heldKeys.add(usage)
        modifiers = modifiers or modifierBit(usage)
        sender.key(usage, pressed = true, repeat = repeat, modifiers = modifiers)
    }

    override fun keyReleased(event: KeyEvent) {
        val sender = sender ?: return
        val usage = hidUsage(event) ?: return
        event.consume()
        release(sender, usage)
        // macOS 在按住 Command 时不发普通键的抬起事件：Command 松开时补发，否则被控端会一直按着该键。
        if (usage == USAGE_LEFT_META || usage == USAGE_RIGHT_META) {
            heldKeys.filter { modifierBit(it) == 0 }.forEach { release(sender, it) }
        }
    }

    override fun keyTyped(event: KeyEvent) = event.consume()

    override fun focusGained(event: FocusEvent) = Unit

    override fun focusLost(event: FocusEvent) = releaseAll()

    /** 抬起所有按着的按钮与按键（先普通键、后修饰键，与真实松手顺序一致）。 */
    fun releaseAll() {
        val sender = sender
        if (sender != null) {
            PointerButton.entries
                .filter { buttons and it.mask != 0 }
                .forEach { sender.pointerButton(it, pressed = false, x, y) }
            heldKeys.sortedBy { modifierBit(it) != 0 }.forEach { release(sender, it) }
        }
        buttons = 0
        heldKeys.clear()
        modifiers = 0
        wheelRemainderX = 0.0
        wheelRemainderY = 0.0
    }

    private fun release(
        sender: InputSender,
        usage: Int,
    ) {
        heldKeys.remove(usage)
        modifiers = modifiers and modifierBit(usage).inv()
        sender.key(usage, pressed = false, repeat = false, modifiers = modifiers)
    }

    private fun move(event: MouseEvent) {
        val sender = sender ?: return
        if (!locate(event)) return
        sender.pointerMove(x, y, buttons)
    }

    /** 把组件坐标换算到画面上的归一化坐标，存进 [x]、[y]；画面尺寸未知时返回 false。 */
    private fun locate(event: MouseEvent): Boolean {
        val videoWidth = videoWidth.toDouble()
        val videoHeight = videoHeight.toDouble()
        val width = component.width.toDouble()
        val height = component.height.toDouble()
        if (videoWidth <= 0 || videoHeight <= 0 || width <= 0 || height <= 0) return false
        val scale = min(width / videoWidth, height / videoHeight)
        val shownWidth = videoWidth * scale
        val shownHeight = videoHeight * scale
        val left = (width - shownWidth) / 2
        val top = (height - shownHeight) / 2
        x = (((event.x - left) / shownWidth).coerceIn(0.0, 1.0) * RealtimeEvent.COORDINATE_MAX).roundToInt()
        y = (((event.y - top) / shownHeight).coerceIn(0.0, 1.0) * RealtimeEvent.COORDINATE_MAX).roundToInt()
        return true
    }

    private companion object {
        /** 一格滚轮在协议里的值（docs/03 §9.3：1/120 格）。 */
        const val WHEEL_DELTA = 120.0
    }
}

private val linux = System.getProperty("os.name").orEmpty().startsWith("Linux")

/**
 * AWT 的按钮号 → 协议的按钮。侧键在 macOS、Windows 上是 4、5；Linux 上 4、5 是横向滚动（见 [horizontalScroll]），侧键往后排成 6、7。
 */
internal fun pointerButton(
    button: Int,
    linux: Boolean,
): PointerButton? =
    when (button) {
        MouseEvent.BUTTON1 -> PointerButton.LEFT
        MouseEvent.BUTTON2 -> PointerButton.MIDDLE
        MouseEvent.BUTTON3 -> PointerButton.RIGHT
        if (linux) 6 else 4 -> PointerButton.BACK
        if (linux) 7 else 5 -> PointerButton.FORWARD
        else -> null
    }

/** X11 把横向滚动当成按钮，AWT 原样交出来：Linux 上 4 为向左一格、5 为向右一格；不是横向滚动时为 0。 */
internal fun horizontalScroll(
    button: Int,
    linux: Boolean,
): Int =
    when {
        !linux -> 0
        button == 4 -> -1
        button == 5 -> 1
        else -> 0
    }
