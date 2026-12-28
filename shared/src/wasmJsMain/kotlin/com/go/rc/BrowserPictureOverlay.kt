package com.go.rc

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * 浏览器里 `<video>` 元素盖在 Compose 的画布之上（docs/02 §3.6）。内容照常画在画布上，画面在它的位置留出一个同样形状的洞
 * （`RemoteVideoSurface`），就露出来了；洞里的鼠标事件也归画布。
 */
object BrowserPictureOverlay : PictureOverlay {
    /** 要留出的位置，窗口里的像素；没有悬浮内容时为 null。 */
    internal var hole by mutableStateOf<Rect?>(null)
        private set

    @Composable
    override fun Show(
        modifier: Modifier,
        fullscreen: Boolean,
        content: @Composable () -> Unit,
    ) {
        Box(modifier.onGloballyPositioned { hole = it.boundsInWindow() }) { content() }
        DisposableEffect(Unit) { onDispose { hole = null } }
    }
}
