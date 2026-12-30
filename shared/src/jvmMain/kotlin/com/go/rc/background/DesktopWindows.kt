package com.go.rc.background

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.go.rc.AppWindow
import com.go.rc.AppWindowScope
import com.go.rc.AppWindows
import java.awt.Dimension
import java.awt.Rectangle

/**
 * 桌面的控制窗口与文件窗口（ADR-042）。共享代码给出现在该开着哪些，[Show] 放在应用这一层，与主窗口并列。
 */
class DesktopWindows(
    override val controlsWidth: Int,
    private val icon: () -> Painter,
    private val bringMainToFront: () -> Unit,
) : AppWindows {
    private var windows by mutableStateOf<List<AppWindow>>(emptyList())

    /** 还开着控制窗口或文件窗口：这时关掉主窗口不能退出应用。 */
    val anyOpen: Boolean get() = windows.isNotEmpty()

    override fun show(windows: List<AppWindow>) {
        this.windows = windows
    }

    override fun showMain() = bringMainToFront()

    @Composable
    fun Show() {
        windows.forEach { window -> key(window.key) { ShowWindow(window) } }
    }

    @Composable
    private fun ShowWindow(app: AppWindow) {
        val session = app.kind == AppWindow.Kind.SESSION
        val state =
            rememberWindowState(
                position = remember { cascade() } ?: WindowPosition(Alignment.Center),
                width = if (session) 1180.dp else 1040.dp,
                height = if (session) 780.dp else 700.dp,
            )
        val fullscreen = remember { if (session) DesktopFullscreen() else null }
        if (fullscreen != null) {
            DisposableEffect(fullscreen) { onDispose { fullscreen.close() } }
            LaunchedEffect(state) { snapshotFlow { state.placement }.collect(fullscreen::onPlacementChanged) }
        }
        Window(
            onCloseRequest = app.onClose,
            state = state,
            title = app.title,
            icon = remember { icon() },
        ) {
            SideEffect { fullscreen?.attach(state, window) }
            remember {
                window.minimumSize =
                    if (session) Dimension(SESSION_MIN_WIDTH, SESSION_MIN_HEIGHT) else Dimension(FILES_MIN_WIDTH, FILES_MIN_HEIGHT)
                if (controlsWidth > 0) window.unifyTitleBar()
            }
            if (controlsWidth > 0) remember(app.dark) { window.applyAppearance(app.dark) }
            LaunchedEffect(app.requests) {
                state.isMinimized = false
                window.toFront()
                window.requestFocus()
            }
            val scope = remember { AppWindowScope(fullscreen, fullscreen) }
            app.content(scope)
        }
    }

    /** 主窗口不参与错开。 */
    var mainWindow: ComposeWindow? = null

    /** 第一个窗口居中（返回 null）；已经开着别的时往右下错开一点，不会正好盖住、看不出有几个。 */
    private fun cascade(): WindowPosition? {
        val open =
            java.awt.Window
                .getWindows()
                .filterIsInstance<ComposeWindow>()
        val last = open.lastOrNull { it.isShowing && !it.isUndecorated && it !== mainWindow } ?: return null
        val moved = Rectangle(last.x + CASCADE, last.y + CASCADE, last.width, last.height)
        // 错开以后会有一截到屏幕外面时，重新从中间开始。
        val screen = last.graphicsConfiguration?.bounds ?: return null
        return if (screen.contains(moved)) WindowPosition(moved.x.dp, moved.y.dp) else null
    }

    private companion object {
        const val CASCADE = 28
        const val SESSION_MIN_WIDTH = 560
        const val SESSION_MIN_HEIGHT = 420
        const val FILES_MIN_WIDTH = 760
        const val FILES_MIN_HEIGHT = 520
    }
}

/**
 * macOS：界面铺到标题栏下面，标题栏透明、不显示标题文字，只留左上角三个按钮（docs/01 §8）；标题栏仍可以拖动窗口。
 * 这几个是 AWT 的公开客户端属性，不支持的系统会忽略。Windows 与 Linux 保留系统标题栏。
 */
fun ComposeWindow.unifyTitleBar() {
    rootPane.putClientProperty("apple.awt.fullWindowContent", true)
    rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
    rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
}

/** 深浅色由应用自己的设置决定，窗口外观要跟着变，否则按钮与系统菜单仍按系统的颜色显示。 */
fun ComposeWindow.applyAppearance(dark: Boolean) =
    rootPane.putClientProperty("apple.awt.windowAppearance", if (dark) "NSAppearanceNameDarkAqua" else "NSAppearanceNameAqua")
