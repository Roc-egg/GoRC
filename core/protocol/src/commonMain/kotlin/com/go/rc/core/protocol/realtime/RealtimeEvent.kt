package com.go.rc.core.protocol.realtime

/**
 * 实时通道（`gorc-input`、`gorc-pointer`、`gorc-cursor`）上的事件（docs/03-protocol-and-security.md §9.3）。
 *
 * 坐标一律是相对当前观看显示器的归一化值：0 为左/上边缘，65535 为右/下边缘，
 * 两端不需要知道对方的像素尺寸和系统缩放比例。
 */
sealed interface RealtimeEvent {
    /** 绝对指针移动；[buttons] 是当前按下的按钮位图（[PointerButtons]），用于丢包后纠正按钮状态。 */
    data class PointerMove(
        val x: Int,
        val y: Int,
        val buttons: Int,
    ) : RealtimeEvent

    /** 相对指针移动（锁定指针的游戏、3D 软件），单位为被控端像素。 */
    data class PointerMoveRelative(
        val dx: Int,
        val dy: Int,
        val buttons: Int,
    ) : RealtimeEvent

    /** 按钮按下或抬起，同时带上发生位置，避免与移动事件走不同通道造成错位。 */
    data class PointerButtonChange(
        val button: PointerButton,
        val pressed: Boolean,
        val x: Int,
        val y: Int,
    ) : RealtimeEvent

    /** 滚轮，单位为 1/120 格（与 Windows WHEEL_DELTA 一致），支持高精度触控板滚动。 */
    data class Wheel(
        val deltaX: Int,
        val deltaY: Int,
    ) : RealtimeEvent

    /**
     * 物理按键，[usage] 为 USB HID Keyboard/Keypad 页（0x07）的 usage ID，与键盘布局无关；
     * 被控端按自己的布局把物理键翻译成字符。
     */
    data class Key(
        val usage: Int,
        val pressed: Boolean,
        val repeat: Boolean,
        val modifiers: Int,
    ) : RealtimeEvent

    /** 输入法已上屏的文本，被控端直接作为 Unicode 文本输入；UTF-8 编码后不超过 [MAX_TEXT_BYTES] 字节。 */
    data class Text(
        val text: String,
    ) : RealtimeEvent

    /** 多点触控；[pointerId] 在一次按下到抬起之间保持不变。 */
    data class Touch(
        val action: TouchAction,
        val pointerId: Int,
        val x: Int,
        val y: Int,
    ) : RealtimeEvent

    /** 被控端 → 主控端：光标位置与形状编号，主控端本地绘制光标以消除光标跟手延迟。 */
    data class CursorPosition(
        val x: Int,
        val y: Int,
        val visible: Boolean,
        /** 光标形状图像的内容哈希（低 32 位）；图像本身经 `gorc-aux` 发送一次后缓存。 */
        val shapeId: Long,
    ) : RealtimeEvent

    companion object {
        /** 归一化坐标最大值。 */
        const val COORDINATE_MAX = 0xFFFF

        /** [Text] 的 UTF-8 字节上限。 */
        const val MAX_TEXT_BYTES = 1024
    }
}

/** 一帧实时数据：帧头 + 事件。 */
data class RealtimeFrame(
    /** 通道内递增的 16 位序号；不可靠通道据此丢弃乱序到达的旧指针位置。 */
    val sequence: Int,
    /** 发送端单调时钟毫秒的低 32 位，用于测量输入延迟。 */
    val timestampMs: Long,
    val event: RealtimeEvent,
)

/** 指针按钮。 */
enum class PointerButton(
    val code: Int,
) {
    LEFT(0),
    RIGHT(1),
    MIDDLE(2),
    BACK(3),
    FORWARD(4),
    ;

    /** 在 [PointerButtons] 位图中对应的位。 */
    val mask: Int get() = 1 shl code

    companion object {
        fun fromCode(code: Int): PointerButton? = entries.firstOrNull { it.code == code }
    }
}

/** 按钮位图的位定义，与 [PointerButton.code] 一一对应。 */
object PointerButtons {
    const val LEFT = 1 shl 0
    const val RIGHT = 1 shl 1
    const val MIDDLE = 1 shl 2
    const val BACK = 1 shl 3
    const val FORWARD = 1 shl 4
}

/** 修饰键位图：低 8 位与 USB HID 启动键盘报告的修饰键字节一致，高位为锁定键状态。 */
object KeyModifiers {
    const val LEFT_CTRL = 1 shl 0
    const val LEFT_SHIFT = 1 shl 1
    const val LEFT_ALT = 1 shl 2
    const val LEFT_META = 1 shl 3
    const val RIGHT_CTRL = 1 shl 4
    const val RIGHT_SHIFT = 1 shl 5
    const val RIGHT_ALT = 1 shl 6
    const val RIGHT_META = 1 shl 7
    const val CAPS_LOCK = 1 shl 8
    const val NUM_LOCK = 1 shl 9
}

/** 触控动作。 */
enum class TouchAction(
    val code: Int,
) {
    DOWN(0),
    MOVE(1),
    UP(2),
    CANCEL(3),
    ;

    companion object {
        fun fromCode(code: Int): TouchAction? = entries.firstOrNull { it.code == code }
    }
}
