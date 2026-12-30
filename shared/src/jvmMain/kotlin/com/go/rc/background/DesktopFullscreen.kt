package com.go.rc.background

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.go.rc.FullscreenHost
import com.go.rc.PictureOverlay
import com.go.rc.core.engine.hideMenuBarInFullscreen
import com.go.rc.core.engine.setBorderlessFullscreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.AWTEvent
import java.awt.Frame
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.MouseInfo
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 桌面会话页的全屏，以及画面上悬浮的小窗口（docs/01 §8.2）。每个控制窗口一个（ADR-042）：窗口建好后由宿主 [attach]，
 * 窗口的摆放变化时调用 [onPlacementChanged]。
 *
 * 快捷键 Ctrl+Alt+Shift+Q（macOS 为 Ctrl+Option+Cmd+Q）在分发按键之前拦下，不发给对方；Esc、F11 对方可能要用，不占。
 */
class DesktopFullscreen :
    FullscreenHost,
    PictureOverlay {
    private val mutableActive = MutableStateFlow(false)
    override val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    private val mutableToggles = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val toggles: Flow<Unit> = mutableToggles.asSharedFlow()

    private var state: WindowState? = null
    private var window: ComposeWindow? = null
    private var before = WindowPlacement.Floating

    /** Windows 上由引擎去掉边框铺满屏幕，这时 Compose 仍以为是普通窗口。 */
    private var borderless = false

    // 开着几个控制窗口时，只切换正在用的那一个。
    private val shortcut =
        KeyEventDispatcher { event ->
            val ours = isFullscreenShortcut(event) && mutableToggles.subscriptionCount.value > 0 && window?.isActive == true
            if (ours && event.id == KeyEvent.KEY_PRESSED) mutableToggles.tryEmit(Unit)
            ours
        }

    init {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(shortcut)
    }

    /** 窗口关掉以后调用。 */
    fun close() = KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(shortcut)

    fun attach(
        state: WindowState,
        window: ComposeWindow,
    ) {
        this.state = state
        this.window = window
    }

    fun onPlacementChanged(placement: WindowPlacement) {
        mutableActive.value = borderless || placement == WindowPlacement.Fullscreen
    }

    override fun enter(portrait: Boolean) {
        val state = state ?: return
        if (mutableActive.value) return
        before = state.placement
        if (!enterBorderless()) state.placement = WindowPlacement.Fullscreen
    }

    override fun exit() {
        val state = state ?: return
        if (borderless) {
            leaveBorderless()
        } else if (state.placement == WindowPlacement.Fullscreen) {
            state.placement = before
        }
    }

    private fun enterBorderless(): Boolean {
        val window = window ?: return false
        // 最大化的窗口先还原，直接改 AWT 的状态：经 Compose 要等下一次重组。
        val maximized = before == WindowPlacement.Maximized
        if (maximized) window.extendedState = window.extendedState and Frame.MAXIMIZED_BOTH.inv()
        borderless = setBorderlessFullscreen(window.windowHandle, fullscreen = true)
        if (borderless) {
            mutableActive.value = true
        } else if (maximized) {
            window.maximize()
        }
        return borderless
    }

    private fun leaveBorderless() {
        val window = window ?: return
        borderless = false
        setBorderlessFullscreen(window.windowHandle, fullscreen = false)
        if (before == WindowPlacement.Maximized) window.maximize()
        mutableActive.value = false
    }

    private fun ComposeWindow.maximize() {
        extendedState = extendedState or Frame.MAXIMIZED_BOTH
    }

    override fun onSessionShown(shown: Boolean) = hideMenuBarInFullscreen(shown)

    override fun pointerFromTopCenter(): IntOffset? {
        val window = window?.takeIf { it.isActive } ?: return null
        val at = MouseInfo.getPointerInfo()?.location ?: return null
        if (window.graphicsConfiguration?.bounds?.contains(at) != true) return null
        // 有刘海的 Mac 上，全屏窗口从刘海下面开始，鼠标可以更高，算在边上。
        return IntOffset(at.x - (window.x + window.width / 2), (at.y - window.y).coerceAtLeast(0))
    }

    @Composable
    override fun TopOverlay(
        visible: Boolean,
        content: @Composable () -> Unit,
    ) {
        TopOverlayWindow(window ?: return, visible, content)
    }

    @Composable
    override fun Show(
        modifier: Modifier,
        fullscreen: Boolean,
        content: @Composable () -> Unit,
    ) {
        val window = window ?: return
        val density = LocalDensity.current
        var bounds by remember { mutableStateOf<Rectangle?>(null) }
        // 原处照样排一份，看不见，只用来得到位置与大小。
        Box(
            modifier.alpha(0f).onGloballyPositioned { coordinates ->
                val at = coordinates.boundsInWindow()
                bounds =
                    with(density) {
                        val left = floor(at.left.toDp().value).toInt()
                        val top = floor(at.top.toDp().value).toInt()
                        Rectangle(left, top, ceil(at.right.toDp().value).toInt() - left, ceil(at.bottom.toDp().value).toInt() - top)
                    }
            },
        ) { content() }
        bounds?.takeIf { it.width > 0 && it.height > 0 }?.let { PictureOverlayWindow(window, it, fullscreen, content) }
    }

    @Composable
    override fun Menu(
        modifier: Modifier,
        onDismiss: () -> Unit,
        content: @Composable () -> Unit,
    ) {
        val owner = window ?: return
        val dismiss by rememberUpdatedState(onDismiss)
        // 菜单不抢焦点（同 TopOverlayWindow），系统不会因为点到别处就告诉它，要自己看：点在别的窗口里、按了 Esc、换了窗口。
        DisposableEffect(owner) {
            val outside =
                AWTEventListener { event ->
                    val elsewhere =
                        event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED &&
                            SwingUtilities.getWindowAncestor(event.component).let { it == null || it === owner }
                    val left = event is WindowEvent && event.id == WindowEvent.WINDOW_DEACTIVATED && event.window === owner
                    if (elsewhere || left) dismiss()
                }
            val escape =
                KeyEventDispatcher { event ->
                    val ours = event.keyCode == KeyEvent.VK_ESCAPE
                    if (ours && event.id == KeyEvent.KEY_PRESSED) dismiss()
                    ours
                }
            Toolkit.getDefaultToolkit().addAWTEventListener(outside, AWTEvent.MOUSE_EVENT_MASK or AWTEvent.WINDOW_EVENT_MASK)
            KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(escape)
            onDispose {
                Toolkit.getDefaultToolkit().removeAWTEventListener(outside)
                KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(escape)
            }
        }
        Show(modifier, fullscreen = false, content)
    }
}

internal fun isFullscreenShortcut(
    event: KeyEvent,
    mac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac"),
): Boolean =
    event.keyCode == KeyEvent.VK_Q && event.isControlDown && event.isAltDown &&
        event.isMetaDown == mac && event.isShiftDown == !mac
