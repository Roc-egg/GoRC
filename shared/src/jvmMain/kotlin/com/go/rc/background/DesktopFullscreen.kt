package com.go.rc.background

import androidx.compose.runtime.Composable
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.go.rc.FullscreenHost
import com.go.rc.core.engine.hideMenuBarInFullscreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.MouseInfo
import java.awt.event.KeyEvent

/**
 * 桌面会话页的全屏（docs/01 §8.2）。窗口建好后由宿主 [attach]，窗口的摆放变化时调用 [onPlacementChanged]。
 *
 * 快捷键 Ctrl+Alt+Shift+Q（macOS 为 Ctrl+Option+Cmd+Q）在分发按键之前拦下，不发给对方；Esc、F11 对方可能要用，不占。
 */
class DesktopFullscreen : FullscreenHost {
    private val mutableActive = MutableStateFlow(false)
    override val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    private val mutableToggles = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val toggles: Flow<Unit> = mutableToggles.asSharedFlow()

    private var state: WindowState? = null
    private var window: ComposeWindow? = null
    private var before = WindowPlacement.Floating

    init {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(
            KeyEventDispatcher { event ->
                val ours = isFullscreenShortcut(event) && mutableToggles.subscriptionCount.value > 0
                if (ours && event.id == KeyEvent.KEY_PRESSED) mutableToggles.tryEmit(Unit)
                ours
            },
        )
    }

    fun attach(
        state: WindowState,
        window: ComposeWindow,
    ) {
        this.state = state
        this.window = window
    }

    fun onPlacementChanged(placement: WindowPlacement) {
        mutableActive.value = placement == WindowPlacement.Fullscreen
    }

    override fun enter(portrait: Boolean) {
        val state = state ?: return
        if (state.placement == WindowPlacement.Fullscreen) return
        before = state.placement
        state.placement = WindowPlacement.Fullscreen
    }

    override fun exit() {
        val state = state ?: return
        if (state.placement == WindowPlacement.Fullscreen) state.placement = before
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
}

internal fun isFullscreenShortcut(
    event: KeyEvent,
    mac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac"),
): Boolean =
    event.keyCode == KeyEvent.VK_Q && event.isControlDown && event.isAltDown &&
        event.isMetaDown == mac && event.isShiftDown == !mac
