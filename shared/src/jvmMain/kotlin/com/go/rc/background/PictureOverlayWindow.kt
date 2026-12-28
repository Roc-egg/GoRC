package com.go.rc.background

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogModalityType
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.go.rc.core.engine.nativeFullscreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent

/**
 * 悬浮在远程画面上的小窗口，[bounds] 为它在 [owner] 内容区里的位置（dp），跟着 [owner] 移动。
 *
 * 要单独一个窗口的原因、与 [owner] 的关系都和 [TopOverlayWindow] 相同。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PictureOverlayWindow(
    owner: ComposeWindow,
    bounds: Rectangle,
    fullscreen: Boolean,
    content: @Composable () -> Unit,
) {
    // 进出全屏时关掉旧的，换好以后再开一个新的，不能只是隐藏：macOS 记得小窗口原来在哪个桌面，再显示时会把人从全屏里拉回去。
    if (!fullscreenSettled(fullscreen)) return
    val state =
        rememberDialogState(
            position = owner.onScreen(bounds).let { WindowPosition(it.x.dp, it.y.dp) },
            size = DpSize(bounds.width.dp, bounds.height.dp),
        )
    DialogWindow(
        onCloseRequest = {},
        state = state,
        title = "",
        decoration = WindowDecoration.Undecorated(),
        transparent = true,
        resizable = false,
        focusable = false,
        modalityType = DialogModalityType.Modeless,
    ) {
        // 直接设窗口的位置，不等下一次重组：拖动主窗口时要跟得上。
        DisposableEffect(owner, bounds) {
            fun follow() {
                if (owner.isShowing) window.bounds = owner.onScreen(bounds)
            }
            val listener =
                object : ComponentAdapter() {
                    override fun componentMoved(event: ComponentEvent) = follow()

                    override fun componentResized(event: ComponentEvent) = follow()
                }
            owner.addComponentListener(listener)
            follow()
            onDispose { owner.removeComponentListener(listener) }
        }
        Box(Modifier.fillMaxSize()) { content() }
    }
}

/** 内容区不一定从窗口的左上角开始：Windows 与 Linux 的标题栏在它上面。 */
private fun ComposeWindow.onScreen(bounds: Rectangle): Rectangle {
    val origin = if (isShowing) contentPane.locationOnScreen else location
    return Rectangle(origin.x + bounds.x, origin.y + bounds.y, bounds.width, bounds.height)
}

/**
 * 窗口进出全屏的动画是不是已经结束。macOS 上动画还没结束时就显示小窗口，它会留在切换之前的桌面里，看不到；
 * 等不到系统的通知时也不能一直不显示。
 */
@Composable
internal fun fullscreenSettled(fullscreen: Boolean): Boolean {
    var settled by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(fullscreen) {
        withTimeoutOrNull(SETTLE_TIMEOUT_MILLIS) {
            while ((nativeFullscreen() ?: fullscreen) != fullscreen) delay(SETTLE_POLL_MILLIS)
        }
        settled = fullscreen
    }
    return settled == fullscreen
}

private const val SETTLE_POLL_MILLIS = 30L
private const val SETTLE_TIMEOUT_MILLIS = 3_000L
