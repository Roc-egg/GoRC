package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.HtmlElementView
import com.go.rc.BrowserPictureOverlay
import com.go.rc.PictureOverlay
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.rtc.BrowserRtcPeer
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorDrawing
import com.go.rc.core.session.link.CursorShape
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.browser.document
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.w3c.dom.HTMLElement
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Web 主控端（B8，docs/02 §3.6）：画面是一个 <video> 元素，经 Compose 的 HtmlElementView 放进界面；BrowserRtcPeer 把远端
// 视频轨的 MediaStream 交给它，浏览器自己解码显示，帧不经过 Kotlin。键鼠事件直接挂在这个元素上（它盖在 Compose 画布之上，
// Compose 收不到这块区域的事件），换算与桌面的 RemoteInputForwarder 相同。浏览器是单线程的，这里不需要同步。
@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    modifier: Modifier,
) {
    val video = remember { (document.createElement("video") as HTMLElement).also { jsSetupVideo(it) } }
    val forwarder = remember(video) { WebInputForwarder(video) }
    DisposableEffect(video, peer) {
        val browserPeer = peer as? BrowserRtcPeer
        browserPeer?.attachVideo(video)
        onDispose { browserPeer?.attachVideo(null) }
    }
    DisposableEffect(forwarder, input) {
        forwarder.sender = input
        onDispose { forwarder.sender = null }
    }
    DisposableEffect(forwarder) {
        forwarder.bind()
        onDispose { forwarder.unbind() }
    }
    // 远端光标：本机指针就在远端指针的位置上（绝对坐标），只需按对方的形状换 CSS 光标（docs/04 §7）。
    LaunchedEffect(video, cursor) {
        try {
            cursor
                .map { it?.let { CursorLook(it.shape, it.visible, it.scale) } }
                .distinctUntilChanged()
                .collect { look -> jsSetCursor(video, cursorCss(look)) }
        } finally {
            jsSetCursor(video, "default")
        }
    }
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val hole = BrowserPictureOverlay.hole
    val density = LocalDensity.current.density
    LaunchedEffect(video, bounds, hole, density) {
        jsClip(
            video,
            hole?.takeIf { it.overlaps(bounds) }?.let { clipAround(it.translate(-bounds.topLeft), bounds.size, density) } ?: "none",
        )
    }
    HtmlElementView(factory = { video }, modifier = modifier.onGloballyPositioned { bounds = it.boundsInWindow() })
}

/** CSS `clip-path`：整块 [size] 减去圆角矩形 [hole]，都是像素，换算成 CSS 的长度。 */
private fun clipAround(
    hole: Rect,
    size: Size,
    density: Float,
): String {
    val left = hole.left / density
    val top = hole.top / density
    val right = hole.right / density
    val bottom = hole.bottom / density
    val r = PictureOverlay.CORNER_RADIUS
    // 外框是画面，内框是圆角矩形；evenodd 让内框变成洞。
    val outer = "M0 0H${size.width / density}V${size.height / density}H0Z"
    val inner =
        "M${left + r} ${top}H${right - r}A$r $r 0 0 1 $right ${top + r}V${bottom - r}A$r $r 0 0 1 ${right - r} $bottom" +
            "H${left + r}A$r $r 0 0 1 $left ${bottom - r}V${top + r}A$r $r 0 0 1 ${left + r} ${top}Z"
    return "path(evenodd, \"$outer$inner\")"
}

/** 与桌面相同：只在操控时由本机绘制（CSS 光标），仅查看时被控端把光标画进画面。 */
actual val remoteCursorDrawing: CursorDrawing = CursorDrawing.WHILE_CONTROLLING

actual val touchRemote: Boolean = false

private data class CursorLook(
    val shape: CursorShape?,
    val visible: Boolean,
    val scale: Float,
)

/** CSS 光标图像的边长上限：浏览器忽略超过 128 像素的自定义光标。 */
private const val MAX_CSS_CURSOR = 128

private val cursorCache = LinkedHashMap<Pair<Long, Float>, String>()

/**
 * 形状像素是被控端显示器的物理像素：先按那块显示器的缩放换成逻辑尺寸（与对方屏幕上看到的大小一致），放不进 128 像素时
 * 等比缩小，热点同比例换算。
 */
private fun cursorCss(look: CursorLook?): String {
    if (look == null) return "default"
    if (!look.visible) return "none"
    val shape = look.shape ?: return "default"
    val key = shape.id to look.scale
    cursorCache[key]?.let { return it }
    val remoteScale = max(look.scale.toDouble(), 0.1)
    val logicalWidth = max(1.0, shape.width / remoteScale)
    val logicalHeight = max(1.0, shape.height / remoteScale)
    val fit = min(1.0, MAX_CSS_CURSOR / max(logicalWidth, logicalHeight))
    val width = max(1, (logicalWidth * fit).roundToInt())
    val height = max(1, (logicalHeight * fit).roundToInt())
    val ratio = fit / remoteScale
    val hotX = (shape.hotX * ratio).roundToInt().coerceIn(0, width - 1)
    val hotY = (shape.hotY * ratio).roundToInt().coerceIn(0, height - 1)
    val url = jsCursorDataUrl(shape.pixels.toUint8Array(), shape.width, shape.height, width, height)
    val css = "url(\"$url\") $hotX $hotY, default"
    cursorCache[key] = css
    if (cursorCache.size > MAX_CACHED_CURSORS) cursorCache.remove(cursorCache.keys.first())
    return css
}

private const val MAX_CACHED_CURSORS = 16

/**
 * 画面元素上的键鼠 → 实时输入帧（docs/03 §9.3）：
 * - 坐标按画面在元素内等比居中（object-fit: contain）后的实际位置换算，黑边上的位置贴到画面边缘；
 * - 按键按物理键位（`KeyboardEvent.code` → HID）转发，被控端按自己的键盘布局与输入法解释；浏览器自己的快捷键
 *   （关闭标签页等）拦不住，其余按键都阻止默认行为；
 * - 失去焦点、换会话时抬起所有按着的键和按钮，避免被控端按键“卡住”。
 */
private class WebInputForwarder(
    private val video: HTMLElement,
) {
    var sender: InputSender? = null
        set(value) {
            if (field === value) return
            releaseAll()
            field = value
        }

    private var unbinder: JsAny? = null
    private var buttons = 0
    private var x = 0
    private var y = 0
    private var modifiers = 0
    private val heldKeys = LinkedHashSet<Int>()
    private var wheelRemainderX = 0.0
    private var wheelRemainderY = 0.0

    fun bind() {
        if (unbinder != null) return
        unbinder =
            jsBindInput(
                video,
                onMove = { offsetX, offsetY -> move(offsetX, offsetY) },
                onButton = { button, pressed, offsetX, offsetY -> button(button, pressed, offsetX, offsetY) },
                onWheel = { deltaX, deltaY, mode -> wheel(deltaX, deltaY, mode) },
                onKey = { code, pressed -> key(code, pressed) },
                onBlur = { releaseAll() },
            )
    }

    fun unbind() {
        releaseAll()
        unbinder?.let { jsInvoke(it) }
        unbinder = null
    }

    private fun move(
        offsetX: Double,
        offsetY: Double,
    ) {
        val sender = sender ?: return
        if (!locate(offsetX, offsetY)) return
        sender.pointerMove(x, y, buttons)
    }

    private fun button(
        index: Int,
        pressed: Boolean,
        offsetX: Double,
        offsetY: Double,
    ) {
        val sender = sender ?: return
        val button = pointerButton(index) ?: return
        if (pressed) {
            if (!locate(offsetX, offsetY)) return
            buttons = buttons or button.mask
        } else {
            if (buttons and button.mask == 0) return
            locate(offsetX, offsetY)
            buttons = buttons and button.mask.inv()
        }
        sender.pointerButton(button, pressed, x, y)
    }

    /** WheelEvent 向下滚为正，协议向上为正；按像素给出时约 100 像素一格（Chrome、Edge 的一格）。 */
    private fun wheel(
        deltaX: Double,
        deltaY: Double,
        mode: Int,
    ) {
        val sender = sender ?: return
        val perNotch =
            when (mode) {
                DOM_DELTA_LINE -> LINES_PER_NOTCH
                DOM_DELTA_PAGE -> 1.0
                else -> PIXELS_PER_NOTCH
            }
        wheelRemainderX += deltaX / perNotch * WHEEL_DELTA
        wheelRemainderY -= deltaY / perNotch * WHEEL_DELTA
        val stepX = wheelRemainderX.toInt()
        val stepY = wheelRemainderY.toInt()
        wheelRemainderX -= stepX
        wheelRemainderY -= stepY
        sender.wheel(stepX, stepY)
    }

    /** 返回是否转发了（转发的按键阻止浏览器的默认行为）。 */
    private fun key(
        code: String,
        pressed: Boolean,
    ): Boolean {
        val sender = sender ?: return false
        val usage = browserKeyUsage(code) ?: return false
        if (pressed) {
            val repeat = !heldKeys.add(usage)
            modifiers = modifiers or browserModifierBit(usage)
            sender.key(usage, pressed = true, repeat = repeat, modifiers = modifiers)
        } else {
            release(sender, usage)
            // macOS 上按住 Command 时浏览器不发普通键的 keyup：Command 松开时补发，否则被控端会一直按着该键。
            if (usage == USAGE_LEFT_META || usage == USAGE_RIGHT_META) {
                heldKeys.filter { browserModifierBit(it) == 0 }.forEach { release(sender, it) }
            }
        }
        return true
    }

    private fun releaseAll() {
        val sender = sender
        if (sender != null) {
            PointerButton.entries
                .filter { buttons and it.mask != 0 }
                .forEach { sender.pointerButton(it, pressed = false, x, y) }
            heldKeys.sortedBy { browserModifierBit(it) != 0 }.forEach { release(sender, it) }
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
        modifiers = modifiers and browserModifierBit(usage).inv()
        sender.key(usage, pressed = false, repeat = false, modifiers = modifiers)
    }

    /** 元素内坐标 → 画面上的归一化坐标，存进 [x]、[y]；画面尺寸未知时返回 false。 */
    private fun locate(
        offsetX: Double,
        offsetY: Double,
    ): Boolean {
        val videoWidth = jsNumber(video, "videoWidth")
        val videoHeight = jsNumber(video, "videoHeight")
        val width = jsNumber(video, "clientWidth")
        val height = jsNumber(video, "clientHeight")
        if (videoWidth <= 0 || videoHeight <= 0 || width <= 0 || height <= 0) return false
        val scale = min(width / videoWidth, height / videoHeight)
        val shownWidth = videoWidth * scale
        val shownHeight = videoHeight * scale
        val left = (width - shownWidth) / 2
        val top = (height - shownHeight) / 2
        x = (((offsetX - left) / shownWidth).coerceIn(0.0, 1.0) * RealtimeEvent.COORDINATE_MAX).roundToInt()
        y = (((offsetY - top) / shownHeight).coerceIn(0.0, 1.0) * RealtimeEvent.COORDINATE_MAX).roundToInt()
        return true
    }

    private fun pointerButton(index: Int): PointerButton? =
        when (index) {
            0 -> PointerButton.LEFT
            1 -> PointerButton.MIDDLE
            2 -> PointerButton.RIGHT
            3 -> PointerButton.BACK
            4 -> PointerButton.FORWARD
            else -> null
        }

    private companion object {
        /** 一格滚轮在协议里的值（docs/03 §9.3：1/120 格）。 */
        const val WHEEL_DELTA = 120.0
        const val PIXELS_PER_NOTCH = 100.0
        const val LINES_PER_NOTCH = 3.0
        const val DOM_DELTA_LINE = 1
        const val DOM_DELTA_PAGE = 2
    }
}

// ---- 浏览器 API 片段 ----

// 静音自动播放（只有画面，浏览器允许不经点击就播放）；可聚焦以接收按键；黑底、等比居中。
private fun jsSetupVideo(video: JsAny): Unit =
    js(
        """{
        video.autoplay = true;
        video.muted = true;
        video.playsInline = true;
        video.disablePictureInPicture = true;
        video.tabIndex = 0;
        video.style.width = '100%';
        video.style.height = '100%';
        video.style.objectFit = 'contain';
        video.style.background = 'black';
        video.style.outline = 'none';
        video.style.display = 'block';
    }""",
    )

private fun jsSetCursor(
    element: JsAny,
    css: String,
): Unit = js("element.style.cursor = css")

/** 外面还包着一层 Compose 放的元素，它不剪，也不能接住洞里的鼠标事件。 */
private fun jsClip(
    element: JsAny,
    path: String,
): Unit =
    js(
        """{
        element.style.clipPath = path;
        element.style.pointerEvents = 'auto';
        if (element.parentElement) element.parentElement.style.pointerEvents = 'none';
    }""",
    )

private fun jsNumber(
    obj: JsAny,
    key: String,
): Double = js("Number(obj[key] || 0)")

private fun jsInvoke(fn: JsAny): Unit = js("fn()")

/**
 * 挂上键鼠监听，返回解除监听的函数。滚轮监听不是 passive 的，才能阻止页面跟着滚动；右键菜单直接屏蔽。
 * 按下鼠标时让元素取得焦点，之后的按键发给它。
 */
private fun jsBindInput(
    video: JsAny,
    onMove: (Double, Double) -> Unit,
    onButton: (Int, Boolean, Double, Double) -> Unit,
    onWheel: (Double, Double, Int) -> Unit,
    onKey: (String, Boolean) -> Boolean,
    onBlur: () -> Unit,
): JsAny =
    js(
        """{
        const move = (e) => onMove(e.offsetX, e.offsetY);
        const down = (e) => { video.focus(); e.preventDefault(); onButton(e.button, true, e.offsetX, e.offsetY); };
        const up = (e) => { e.preventDefault(); onButton(e.button, false, e.offsetX, e.offsetY); };
        const wheel = (e) => { e.preventDefault(); onWheel(e.deltaX, e.deltaY, e.deltaMode); };
        const keyDown = (e) => { if (!e.isComposing && onKey(e.code, true)) e.preventDefault(); };
        const keyUp = (e) => { if (onKey(e.code, false)) e.preventDefault(); };
        const menu = (e) => e.preventDefault();
        const blur = () => onBlur();
        video.addEventListener('mousemove', move);
        video.addEventListener('mousedown', down);
        window.addEventListener('mouseup', up);
        video.addEventListener('wheel', wheel, { passive: false });
        video.addEventListener('keydown', keyDown);
        video.addEventListener('keyup', keyUp);
        video.addEventListener('contextmenu', menu);
        video.addEventListener('blur', blur);
        return () => {
            video.removeEventListener('mousemove', move);
            video.removeEventListener('mousedown', down);
            window.removeEventListener('mouseup', up);
            video.removeEventListener('wheel', wheel);
            video.removeEventListener('keydown', keyDown);
            video.removeEventListener('keyup', keyUp);
            video.removeEventListener('contextmenu', menu);
            video.removeEventListener('blur', blur);
        };
    }""",
    )

// 预乘 RGBA → 普通 RGBA（ImageData 不是预乘的），画进画布后缩放到目标尺寸，导出 PNG data URL 作为 CSS 光标。
private fun jsCursorDataUrl(
    rgba: JsAny,
    width: Int,
    height: Int,
    outWidth: Int,
    outHeight: Int,
): String =
    js(
        """{
        const source = document.createElement('canvas');
        source.width = width;
        source.height = height;
        const context = source.getContext('2d');
        const image = context.createImageData(width, height);
        for (let i = 0; i < width * height; i++) {
            const a = rgba[i * 4 + 3];
            image.data[i * 4 + 3] = a;
            if (a > 0) {
                image.data[i * 4] = Math.min(255, Math.round(rgba[i * 4] * 255 / a));
                image.data[i * 4 + 1] = Math.min(255, Math.round(rgba[i * 4 + 1] * 255 / a));
                image.data[i * 4 + 2] = Math.min(255, Math.round(rgba[i * 4 + 2] * 255 / a));
            }
        }
        context.putImageData(image, 0, 0);
        const out = document.createElement('canvas');
        out.width = outWidth;
        out.height = outHeight;
        const outContext = out.getContext('2d');
        outContext.imageSmoothingQuality = 'high';
        outContext.drawImage(source, 0, 0, outWidth, outHeight);
        return out.toDataURL('image/png');
    }""",
    )

internal fun ByteArray.toUint8Array(): JsAny {
    val array = jsNewUint8Array(size)
    for (index in indices) jsSetByte(array, index, this[index].toInt() and 0xff)
    return array
}

private fun jsNewUint8Array(size: Int): JsAny = js("new Uint8Array(size)")

private fun jsSetByte(
    array: JsAny,
    index: Int,
    value: Int,
): Unit = js("array[index] = value")
