package com.go.rc.ui.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.PointerButtons
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorShape
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** 移动端主控的输入方式（docs/01 §8.2）。 */
enum class TouchInputMode {
    /** 触控板（默认）：屏幕当触控板，单指移动光标、单击左键、双指单击或长按后松手右键、双指滑动滚动、长按后拖动为拖拽。 */
    TRACKPAD,

    /** 直接触控：点哪里就点哪里，单指拖动为按住左键拖动，长按后松手为右键，适合控制手机、平板。 */
    DIRECT,
}

/**
 * 触屏主控端的远程画面（B8，Android / iOS / 鸿蒙）：平台画面组件（[RemoteVideoSurface]）按视频宽高比放在这里算出的位置，
 * 上面叠一层 Compose 的光标与手势层。
 *
 * - 缩放与平移只改画面组件的布局位置与尺寸（不用图层变换，SurfaceView 不可靠），双指捏合缩放（1–5 倍），
 *   放大时双指拖动平移（触控板模式下视口还会跟着光标走）；没放大时双指拖动是滚轮。
 * - 坐标换算：屏幕上的点 → 画面区域内的比例 → 远端显示器的归一化坐标 0–65535（与桌面主控相同）。
 * - 光标（docs/04 §7）：触控板模式下光标位置由本机计算（零延迟），对方自己移动了光标（我们半秒内没有操作）时采用对方的位置；
 *   直接触控模式下显示对方报告的位置。形状来自被控端，按画面缩放显示，至少 16dp 高。
 * - [input] 为 null（仅查看）时只能缩放平移，不发送输入。
 * - [remoteIsTouch]：对方是手机，那里的右键是“返回”，所以长按就是手指按着不放，不是右键。
 */
@Composable
internal fun TouchRemoteView(
    peer: RtcPeer,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    mode: TouchInputMode,
    remoteIsTouch: Boolean,
    /** 被控端正在看的显示器的像素宽度（光标形状按它与画面宽度的比例缩放）；未知时按视频宽度。 */
    remoteDisplayWidth: Int?,
    /** 由会话页持有：工具栏按画面的位置放到旁边的黑边里（[TouchToolbar]）。 */
    viewport: Viewport,
    /** 由会话页持有：工具栏上的“右键”点在光标的位置。 */
    pointer: TouchPointer,
    /** 手指碰到画面。 */
    onTouch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnTouch by rememberUpdatedState(onTouch)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val remoteCursor by cursor.collectAsState()
    // 视频尺寸很少变化，低频读引擎统计即可。
    LaunchedEffect(peer) {
        while (true) {
            val stats = peer.videoStats()
            if (stats.width > 0 && stats.height > 0) viewport.video = IntSize(stats.width, stats.height)
            delay(VIDEO_SIZE_POLL_MILLIS)
        }
    }
    // 对方自己移动了光标（我们最近没有操作）：触控板模式的本机光标跟过去。
    LaunchedEffect(remoteCursor?.x, remoteCursor?.y) {
        val remote = remoteCursor ?: return@LaunchedEffect
        pointer.adoptRemote(remote.x, remote.y)
    }
    val density = LocalDensity.current
    val rect = viewport.rect
    Box(
        modifier =
            modifier
                .clipToBounds()
                .onSizeChanged { viewport.container = it.toSize() },
    ) {
        val videoModifier =
            with(density) {
                Modifier
                    .layoutAt(rect)
                    .size(rect.width.toDp(), rect.height.toDp())
            }
        RemoteVideoSurface(peer = peer, input = null, cursor = cursor, modifier = videoModifier)
        val shape = remoteCursor?.shape
        val image = shape?.let { rememberCursorImage(it) }
        val minCursorHeight = with(density) { MIN_CURSOR_HEIGHT.toPx() }
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .pointerInput(mode, input, remoteIsTouch, pointer) {
                        handleGestures(
                            mode,
                            input,
                            remoteIsTouch,
                            viewport,
                            pointer,
                            // 震一下：告诉用户按够了，这时松手是右键，拖动是拖拽。
                            onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                            onTouch = { currentOnTouch() },
                        )
                    },
        ) {
            val position =
                when {
                    mode == TouchInputMode.TRACKPAD && input != null -> pointer.position
                    remoteCursor?.visible == true -> Offset(remoteCursor!!.x.toFloat(), remoteCursor!!.y.toFloat())
                    else -> null
                }
            if (position != null && rect.width > 0) {
                drawRemoteCursor(
                    viewport.toScreen(position),
                    shape,
                    image,
                    rect.width / (remoteDisplayWidth ?: viewport.video.width).coerceAtLeast(1),
                    minCursorHeight,
                )
            }
        }
    }
}

/** 视口：容器尺寸、视频尺寸、缩放与平移 → 画面在容器里的矩形。都是 Compose 状态，改动触发重新布局与绘制。 */
@Stable
internal class Viewport {
    var container by mutableStateOf(Size.Zero)
    var video by mutableStateOf(IntSize.Zero)
    var zoom by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)

    /** 画面区域：等比放进容器居中，再按缩放放大、按平移移动。 */
    val rect: Rect
        get() {
            if (container.width <= 0f || container.height <= 0f) return Rect.Zero
            if (video.width <= 0 || video.height <= 0) return Rect(Offset.Zero, container)
            val fit = min(container.width / video.width, container.height / video.height)
            val width = video.width * fit * zoom
            val height = video.height * fit * zoom
            val left = (container.width - width) / 2 + pan.x
            val top = (container.height - height) / 2 + pan.y
            return Rect(left, top, left + width, top + height)
        }

    /** 以 [focus] 为中心缩放（那一点下的画面内容保持不动）。 */
    fun zoomBy(
        factor: Float,
        focus: Offset,
    ) {
        val before = rect
        if (before.width <= 0f) return
        val relative = Offset((focus.x - before.left) / before.width, (focus.y - before.top) / before.height)
        zoom = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        val after = rect
        pan += focus - Offset(after.left + relative.x * after.width, after.top + relative.y * after.height)
        clamp()
    }

    fun panBy(delta: Offset) {
        pan += delta
        clamp()
    }

    /** 回到完整的画面。 */
    fun reset() {
        zoom = 1f
        pan = Offset.Zero
    }

    /** 放大时画面不留出空白边，没放大时居中。 */
    fun clamp() {
        val width = rect.width
        val height = rect.height
        val maxX = max(0f, (width - container.width) / 2)
        val maxY = max(0f, (height - container.height) / 2)
        pan = Offset(pan.x.coerceIn(-maxX, maxX), pan.y.coerceIn(-maxY, maxY))
    }

    /** 屏幕上的点 → 远端归一化坐标（超出画面时取边缘）。 */
    fun toRemote(point: Offset): Offset {
        val area = rect
        if (area.width <= 0f || area.height <= 0f) return Offset.Zero
        val x = ((point.x - area.left) / area.width).coerceIn(0f, 1f) * COORDINATE_MAX
        val y = ((point.y - area.top) / area.height).coerceIn(0f, 1f) * COORDINATE_MAX
        return Offset(x, y)
    }

    /** 远端归一化坐标 → 屏幕上的点。 */
    fun toScreen(remote: Offset): Offset {
        val area = rect
        return Offset(area.left + remote.x / COORDINATE_MAX * area.width, area.top + remote.y / COORDINATE_MAX * area.height)
    }

    /** 触控板模式：光标走到视口边缘附近时平移视口，让光标留在屏幕内。 */
    fun follow(screen: Offset) {
        if (zoom <= 1.01f) return
        val margin = min(container.width, container.height) * FOLLOW_MARGIN
        var dx = 0f
        var dy = 0f
        if (screen.x < margin) dx = margin - screen.x
        if (screen.x > container.width - margin) dx = container.width - margin - screen.x
        if (screen.y < margin) dy = margin - screen.y
        if (screen.y > container.height - margin) dy = container.height - margin - screen.y
        if (dx != 0f || dy != 0f) panBy(Offset(dx, dy))
    }
}

/** 触控板模式的本机光标（远端归一化坐标）与按钮状态；只在主线程上读写。 */
@Stable
internal class TouchPointer {
    var position by mutableStateOf(Offset(COORDINATE_MAX / 2f, COORDINATE_MAX / 2f))
    var buttons = 0

    /** 直接触控模式下按了工具栏的“右键”：下一次点画面是右键。 */
    var rightClickNext by mutableStateOf(false)
    private var lastLocalMove = 0L
    private var seededFromRemote = false

    fun moveLocal(
        to: Offset,
        now: Long,
    ) {
        position = Offset(to.x.coerceIn(0f, COORDINATE_MAX.toFloat()), to.y.coerceIn(0f, COORDINATE_MAX.toFloat()))
        lastLocalMove = now
    }

    /** 工具栏的“右键”：触控板模式立即点在光标处；直接触控模式没有光标可依，改为下一次点画面时点右键，再按一次取消。 */
    fun toolbarRightClick(
        mode: TouchInputMode,
        input: InputSender,
    ) {
        when (mode) {
            TouchInputMode.TRACKPAD -> input.click(PointerButton.RIGHT, position)
            TouchInputMode.DIRECT -> rightClickNext = !rightClickNext
        }
    }

    /** 第一次收到对方位置时采用；之后只在我们半秒内没有移动时采用（对方本机的人在动鼠标）。 */
    fun adoptRemote(
        x: Int,
        y: Int,
    ) {
        val now = currentMillis()
        if (seededFromRemote && now - lastLocalMove < ADOPT_REMOTE_AFTER_MILLIS) return
        seededFromRemote = true
        position = Offset(x.toFloat(), y.toFloat())
    }
}

/** 手势：单指、双指的轻点、拖动、长按与捏合，按输入方式翻译成远端的指针、按钮与滚轮。 */
internal suspend fun androidx.compose.ui.input.pointer.PointerInputScope.handleGestures(
    mode: TouchInputMode,
    input: InputSender?,
    remoteIsTouch: Boolean,
    viewport: Viewport,
    pointer: TouchPointer,
    onLongPress: () -> Unit,
    onTouch: () -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown()
        onTouch()
        val downPosition = down.position
        val downTime = down.uptimeMillis
        var maxPointers = 1
        var moved = false
        var longPressed = false
        var dragging = false
        var cancelled = false
        var twoFinger = TwoFinger.UNDECIDED
        var startCentroid = Offset.Unspecified
        var startSpread = 0f
        var lastCentroid = Offset.Unspecified
        var lastSpread = 0f
        var lastPosition = downPosition
        var lastUptime = downTime
        var scrollRemainder = Offset.Zero

        fun send(
            remote: Offset,
            buttons: Int,
        ) {
            input?.pointerMove(remote.x.roundToInt(), remote.y.roundToInt(), buttons)
        }

        fun click(
            button: PointerButton,
            remote: Offset,
        ) {
            pointer.rightClickNext = false
            input?.click(button, remote)
        }

        fun press(
            pressed: Boolean,
            remote: Offset,
        ) {
            val sender = input ?: return
            pointer.buttons = if (pressed) PointerButtons.LEFT else 0
            sender.pointerButton(PointerButton.LEFT, pressed, remote.x.roundToInt(), remote.y.roundToInt())
        }

        while (true) {
            val remaining = LONG_PRESS_MILLIS - (lastUptime - downTime)
            val event =
                if (!moved && !longPressed && maxPointers == 1 && remaining > 0) {
                    withTimeoutOrNull(remaining) { awaitPointerEvent() }
                } else {
                    awaitPointerEvent()
                }
            if (event == null) {
                // 单指按住不动够久：等手指的下一步，松手是右键，拖动是拖拽。
                longPressed = true
                if (input != null) onLongPress()
                if (remoteIsTouch) {
                    press(true, if (mode == TouchInputMode.TRACKPAD) pointer.position else viewport.toRemote(downPosition))
                    dragging = true
                }
                continue
            }
            event.changes.firstOrNull()?.let { lastUptime = it.uptimeMillis }
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) {
                // 系统中途收走了手势（从边缘滑动返回、下拉通知）：抬起是补发的、已被消费，不是用户松手，不能当成点击。
                cancelled = event.changes.any { it.isConsumed }
                break
            }
            maxPointers = max(maxPointers, pressed.size)
            if (maxPointers == 1) {
                val change = pressed.first()
                if (!moved && (change.position - downPosition).getDistance() > slop) moved = true
                if (moved) {
                    when (mode) {
                        TouchInputMode.TRACKPAD -> {
                            if (longPressed && !dragging) {
                                press(true, pointer.position)
                                dragging = true
                            }
                            val delta = change.positionChange()
                            val area = viewport.rect
                            if (area.width > 0f) {
                                val scale = COORDINATE_MAX * TRACKPAD_SPEED / area.width
                                val next = pointer.position + Offset(delta.x * scale, delta.y * scale)
                                pointer.moveLocal(next, currentMillis())
                                send(pointer.position, pointer.buttons)
                                viewport.follow(viewport.toScreen(pointer.position))
                            }
                        }

                        TouchInputMode.DIRECT -> {
                            if (!dragging) {
                                press(true, viewport.toRemote(downPosition))
                                dragging = true
                            }
                            send(viewport.toRemote(change.position), pointer.buttons)
                        }
                    }
                }
                lastPosition = change.position
                change.consume()
                continue
            }
            // 两指及以上：先判断是捏合（缩放）还是平移（滚轮或平移视口），一次手势内不再改变。
            if (dragging) {
                press(false, if (mode == TouchInputMode.TRACKPAD) pointer.position else viewport.toRemote(lastPosition))
                dragging = false
            }
            // 手指总是先后抬起的：只剩一指时手势已经做完，等它抬起。照样算下去，间距会变成 0，被当成捏合——双指轻点点不出右键，
            // 捏合好的画面一抬手就弹回原来大小。
            if (pressed.size < 2) {
                pressed.forEach(PointerInputChange::consume)
                continue
            }
            val centroid = pressed.fold(Offset.Zero) { sum, change -> sum + change.position } / pressed.size.toFloat()
            val spread = pressed.sumOf { (it.position - centroid).getDistance().toDouble() }.toFloat() / pressed.size
            if (!startCentroid.isSpecified()) {
                startCentroid = centroid
                startSpread = spread
                lastCentroid = centroid
                lastSpread = spread
            }
            if (twoFinger == TwoFinger.UNDECIDED) {
                twoFinger =
                    when {
                        abs(spread - startSpread) > slop * 1.5f -> {
                            TwoFinger.PINCH
                        }

                        (centroid - startCentroid).getDistance() > slop -> {
                            if (viewport.zoom > 1.01f && mode == TouchInputMode.DIRECT) TwoFinger.PAN else TwoFinger.SCROLL
                        }

                        else -> {
                            TwoFinger.UNDECIDED
                        }
                    }
            }
            when (twoFinger) {
                TwoFinger.PINCH -> {
                    if (lastSpread > 0f) viewport.zoomBy(spread / lastSpread, centroid)
                    viewport.panBy(centroid - lastCentroid)
                }

                TwoFinger.PAN -> {
                    viewport.panBy(centroid - lastCentroid)
                }

                TwoFinger.SCROLL -> {
                    // 手指向下滑 = 内容向下 = 向上滚（协议里 deltaY > 0 向上）；手指向右滑 = 向左滚。
                    val delta = centroid - lastCentroid
                    val total = scrollRemainder + Offset(-delta.x * SCROLL_UNITS_PER_PX, delta.y * SCROLL_UNITS_PER_PX)
                    val dx = total.x.toInt()
                    val dy = total.y.toInt()
                    scrollRemainder = total - Offset(dx.toFloat(), dy.toFloat())
                    if (dx != 0 || dy != 0) input?.wheel(dx, dy)
                }

                TwoFinger.UNDECIDED -> {}
            }
            lastCentroid = centroid
            lastSpread = spread
            pressed.forEach(PointerInputChange::consume)
        }

        // 手指全部抬起。
        when {
            dragging -> {
                press(false, if (mode == TouchInputMode.TRACKPAD) pointer.position else viewport.toRemote(lastPosition))
            }

            cancelled -> {}

            maxPointers == 1 && !moved -> {
                click(
                    if (longPressed || pointer.rightClickNext) PointerButton.RIGHT else PointerButton.LEFT,
                    if (mode == TouchInputMode.TRACKPAD) pointer.position else viewport.toRemote(downPosition),
                )
            }

            maxPointers == 2 && twoFinger == TwoFinger.UNDECIDED -> {
                // 双指轻点：右键（触控板在光标处，直接触控在两指中间）。
                val at = if (mode == TouchInputMode.TRACKPAD) pointer.position else viewport.toRemote(startCentroid)
                click(PointerButton.RIGHT, at)
            }
        }
        pointer.buttons = 0
    }
}

private enum class TwoFinger { UNDECIDED, PINCH, SCROLL, PAN }

/** 移到 [remote]（远端归一化坐标）点一下。 */
private fun InputSender.click(
    button: PointerButton,
    remote: Offset,
) {
    val x = remote.x.roundToInt()
    val y = remote.y.roundToInt()
    pointerMove(x, y, buttons = 0)
    pointerButton(button, pressed = true, x = x, y = y)
    pointerButton(button, pressed = false, x = x, y = y)
}

/** 在 [at]（热点位置）画光标：形状按画面缩放，至少 [minHeight] 像素高；还没有形状时画一个简单的箭头。 */
private fun DrawScope.drawRemoteCursor(
    at: Offset,
    shape: CursorShape?,
    image: ImageBitmap?,
    videoScale: Float,
    minHeight: Float,
) {
    if (shape == null || image == null) {
        drawDefaultArrow(at, minHeight)
        return
    }
    val scale = max(videoScale, minHeight / shape.height)
    val width = (shape.width * scale).roundToInt().coerceAtLeast(1)
    val height = (shape.height * scale).roundToInt().coerceAtLeast(1)
    val left = (at.x - shape.hotX * scale).roundToInt()
    val top = (at.y - shape.hotY * scale).roundToInt()
    drawImage(image, dstOffset = IntOffset(left, top), dstSize = IntSize(width, height))
}

/** 默认箭头（形状还没到）：白边黑芯。 */
private fun DrawScope.drawDefaultArrow(
    at: Offset,
    height: Float,
) {
    val path =
        androidx.compose.ui.graphics.Path().apply {
            moveTo(at.x, at.y)
            lineTo(at.x, at.y + height)
            lineTo(at.x + height * 0.28f, at.y + height * 0.72f)
            lineTo(at.x + height * 0.7f, at.y + height * 0.7f)
            close()
        }
    drawPath(path, androidx.compose.ui.graphics.Color.Black)
    drawPath(
        path,
        androidx.compose.ui.graphics.Color.White,
        style =
            androidx.compose.ui.graphics.drawscope
                .Stroke(width = height / 12),
    )
}

/** 把画面组件放到 [rect]（容器坐标）：布局位置而不是图层变换，SurfaceView 也能正确移动。 */
private fun Modifier.layoutAt(rect: Rect): Modifier =
    this.then(
        Modifier.layout { measurable, constraints ->
            val width = rect.width.roundToInt().coerceAtLeast(0)
            val height = rect.height.roundToInt().coerceAtLeast(0)
            val placeable =
                measurable.measure(
                    androidx.compose.ui.unit.Constraints
                        .fixed(width, height),
                )
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.place(rect.left.roundToInt(), rect.top.roundToInt())
            }
        },
    )

/** 光标形状的位图按编号缓存在组合里（同一编号内容相同）。 */
@Composable
private fun rememberCursorImage(shape: CursorShape): ImageBitmap = remember(shape.id, shape) { cursorImageBitmap(shape) }

/** 预乘 RGBA 的光标形状 → 平台位图。 */
internal expect fun cursorImageBitmap(shape: CursorShape): ImageBitmap

private fun Offset.isSpecified(): Boolean = this != Offset.Unspecified && !x.isNaN()

private val clockStart = TimeSource.Monotonic.markNow()

private fun currentMillis(): Long = clockStart.elapsedNow().inWholeMilliseconds

private const val COORDINATE_MAX = RealtimeEvent.COORDINATE_MAX
private const val MAX_ZOOM = 5f
private const val VIDEO_SIZE_POLL_MILLIS = 500L
private const val LONG_PRESS_MILLIS = 500L
private const val ADOPT_REMOTE_AFTER_MILLIS = 500L

/** 触控板速度：手指在画面上划过的距离 × 1.6 = 光标移动的距离（与系统触控板的手感接近）。 */
private const val TRACKPAD_SPEED = 1.6f

/** 双指滑动 1 像素对应的滚轮量（1/120 格）：约 40 像素一格。 */
private const val SCROLL_UNITS_PER_PX = 3f

/** 视口跟随光标时，离边缘保留的比例。 */
private const val FOLLOW_MARGIN = 0.12f

private val MIN_CURSOR_HEIGHT = 16.dp
