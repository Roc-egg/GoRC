package com.go.rc.controlled

/**
 * 注入手势的一小段：手指从起点移到终点。[starts] 为手指刚按下；[continues] 为段末手指仍按着，下一段从终点接着走。
 * 坐标是屏幕像素。
 */
data class GestureSegment(
    val fromX: Float,
    val fromY: Float,
    val toX: Float,
    val toY: Float,
    val durationMillis: Long,
    val starts: Boolean,
    val continues: Boolean,
)

/**
 * 把远端鼠标变成单指触摸（Android 被控，ADR-026）：左键按住即手指按着，滚轮变成滑动。
 *
 * 无障碍服务一次只能执行一段手势，下一段要等上一段的回调：按下、移动、抬起在这里排队，积压的移动只留最新位置，
 * 所以拖动始终追着对方的指针而不会越拖越慢。滚轮停下后手指先停一会儿再抬起，既能接上连续的滚动，也不会触发惯性滑动。
 *
 * 不是线程安全的：调用方把输入事件与系统回调都放在同一个线程上。[dispatch] 返回 false 表示系统没有接受这一段。
 */
class TouchGestures(
    private val dispatch: (GestureSegment) -> Boolean,
) {
    private sealed interface Op {
        class Press(
            val x: Float,
            val y: Float,
        ) : Op

        class Move(
            val x: Float,
            val y: Float,
        ) : Op

        class Release(
            val x: Float,
            val y: Float,
        ) : Op

        class Scroll(
            val x: Float,
            val y: Float,
            val dx: Float,
            val dy: Float,
        ) : Op
    }

    /** 手指当前在做什么；段与段之间保持。 */
    private enum class Finger { UP, DRAGGING, SCROLLING, SCROLL_LINGERING }

    private val queue = ArrayDeque<Op>()
    private var busy = false
    private var finger = Finger.UP
    private var fingerX = 0f
    private var fingerY = 0f
    private var width = 0f
    private var height = 0f

    /** 对方的左键按着（包括排队中还没执行的）。 */
    private var pressed = false

    /** 手势被系统取消（本机有人碰了屏幕）后忽略剩余的拖动，直到对方重新按下。 */
    private var ignoring = false

    /** 屏幕像素尺寸；旋转后重新设置。 */
    fun setBounds(
        width: Int,
        height: Int,
    ) {
        this.width = width.toFloat()
        this.height = height.toFloat()
    }

    fun press(
        x: Float,
        y: Float,
    ) {
        pressed = true
        ignoring = false
        queue.addLast(Op.Press(x, y))
        pump()
    }

    fun move(
        x: Float,
        y: Float,
    ) {
        if (!pressed || ignoring) return
        if (queue.lastOrNull() is Op.Move) queue.removeLast()
        queue.addLast(Op.Move(x, y))
        pump()
    }

    fun release(
        x: Float,
        y: Float,
    ) {
        if (!pressed) return
        pressed = false
        if (ignoring) return
        queue.addLast(Op.Release(x, y))
        pump()
    }

    /** 手指从 ([x], [y]) 起移动 ([dx], [dy]) 像素；左键按着时忽略。 */
    fun scroll(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
    ) {
        if (pressed) return
        val last = queue.lastOrNull()
        if (last is Op.Scroll) {
            queue.removeLast()
            queue.addLast(Op.Scroll(last.x, last.y, last.dx + dx, last.dy + dy))
        } else {
            queue.addLast(Op.Scroll(x, y, dx, dy))
        }
        pump()
    }

    /** 会话结束：丢掉排队的操作，手指还按着就抬起。 */
    fun liftAll() {
        queue.clear()
        pressed = false
        ignoring = false
        if (finger != Finger.UP) queue.addLast(Op.Release(fingerX, fingerY))
        pump()
    }

    /** 系统执行完了上一段。 */
    fun onSegmentCompleted() {
        busy = false
        pump()
    }

    /** 系统取消了上一段（本机有人碰屏幕、服务被打断）：手指已经不在屏幕上。 */
    fun onSegmentCancelled() {
        busy = false
        abandon()
        pump()
    }

    private fun abandon() {
        finger = Finger.UP
        while (queue.isNotEmpty() && queue.first() !is Op.Press) queue.removeFirst()
        ignoring = pressed && queue.isEmpty()
    }

    private fun pump() {
        while (!busy) {
            val op = queue.firstOrNull()
            when {
                // 滚动后面跟着别的操作，或没有后续：先让滚动的手指停住再抬起。
                finger == Finger.SCROLLING && op !is Op.Scroll -> {
                    submit(fingerX, fingerY, if (op == null) SCROLL_LINGER_MILLIS else SCROLL_SETTLE_MILLIS, Finger.SCROLL_LINGERING)
                }

                finger == Finger.SCROLL_LINGERING && op !is Op.Scroll -> {
                    submit(fingerX, fingerY, TOUCH_MILLIS, Finger.UP)
                }

                op == null -> {
                    return
                }

                else -> {
                    queue.removeFirst()
                    perform(op)
                }
            }
        }
    }

    private fun perform(op: Op) {
        when (op) {
            is Op.Press -> {
                // 上一次拖动没有正常结束（事件丢失）：先抬起再按下。
                if (finger != Finger.UP) {
                    queue.addFirst(op)
                    submit(fingerX, fingerY, TOUCH_MILLIS, Finger.UP)
                } else {
                    submit(op.x, op.y, TOUCH_MILLIS, Finger.DRAGGING)
                }
            }

            is Op.Move -> {
                if (finger == Finger.DRAGGING && (op.x != fingerX || op.y != fingerY)) submit(op.x, op.y, MOVE_MILLIS, Finger.DRAGGING)
            }

            is Op.Release -> {
                if (finger != Finger.UP) submit(op.x, op.y, TOUCH_MILLIS, Finger.UP)
            }

            is Op.Scroll -> {
                performScroll(op)
            }
        }
    }

    /** 手指滑到屏幕边缘仍没滚完时，抬起后回到起点接着滚。 */
    private fun performScroll(op: Op.Scroll) {
        val starting = finger == Finger.UP
        val fromX = if (starting) op.x.coerceIn(0f, width) else fingerX
        val fromY = if (starting) op.y.coerceIn(0f, height) else fingerY
        val toX = (fromX + op.dx).coerceIn(width * EDGE, width * (1 - EDGE))
        val toY = (fromY + op.dy).coerceIn(height * EDGE, height * (1 - EDGE))
        val restX = remaining(op.dx, toX - fromX)
        val restY = remaining(op.dy, toY - fromY)
        val progressed = restX != op.dx || restY != op.dy
        if (!progressed) {
            // 起点就在边缘、没有余地：放弃，免得原地打转；已经在滑动则先抬起，从起点重来。
            if (starting) return
            queue.addFirst(op)
            submit(fingerX, fingerY, SCROLL_SETTLE_MILLIS, Finger.UP)
            return
        }
        if (restX != 0f || restY != 0f) queue.addFirst(Op.Scroll(op.x, op.y, restX, restY))
        if (starting) {
            fingerX = fromX
            fingerY = fromY
        }
        submit(toX, toY, SCROLL_MILLIS, Finger.SCROLLING)
    }

    /** 这一轴上还差多少没有移动；反方向的移动（被边缘夹回来）不算。 */
    private fun remaining(
        wanted: Float,
        moved: Float,
    ): Float {
        if (wanted == 0f) return 0f
        val done = if (wanted > 0) moved.coerceIn(0f, wanted) else moved.coerceIn(wanted, 0f)
        val rest = wanted - done
        return if (rest > -1f && rest < 1f) 0f else rest
    }

    private fun submit(
        x: Float,
        y: Float,
        durationMillis: Long,
        next: Finger,
    ) {
        val starts = finger == Finger.UP
        val fromScroll = next == Finger.SCROLLING
        val segment =
            GestureSegment(
                // 按下时没有位移；滚动从按下的位置直接滑出去。
                fromX = if (starts && !fromScroll) x else fingerX,
                fromY = if (starts && !fromScroll) y else fingerY,
                toX = x,
                toY = y,
                durationMillis = durationMillis,
                starts = starts,
                continues = next != Finger.UP,
            )
        busy = true
        fingerX = x
        fingerY = y
        finger = next
        if (!dispatch(segment)) {
            busy = false
            abandon()
        }
    }

    private companion object {
        /** 按下、抬起各占的时长：越短，点击越跟手。 */
        const val TOUCH_MILLIS = 10L

        /** 拖动时每段的时长：太短系统回调跟不上，太长会滞后。 */
        const val MOVE_MILLIS = 16L
        const val SCROLL_MILLIS = 40L

        /** 滚轮停下后手指停留多久再抬起：期间又滚就接着滑，不必重新越过触摸阈值。 */
        const val SCROLL_LINGER_MILLIS = 120L

        /** 后面还有别的操作时，停这么久已足够让速度归零、不触发惯性。 */
        const val SCROLL_SETTLE_MILLIS = 50L

        /** 滑动不进入屏幕边缘这一圈，避免被当成系统的返回、回桌面手势。 */
        const val EDGE = 0.06f
    }
}
