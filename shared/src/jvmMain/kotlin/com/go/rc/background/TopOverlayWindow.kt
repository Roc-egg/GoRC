package com.go.rc.background

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogModalityType
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.go.rc.core.engine.fullscreenSettled
import com.go.rc.core.engine.stickToTopOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import kotlin.math.ceil

/**
 * 从 [owner] 上边中间滑下来的小窗口（docs/01 §8.2 的全屏工具栏）。
 *
 * 要单独一个窗口：远程画面是重量级图层，同一个窗口里的内容盖不到它上面（docs/02 §3.4）。属于 [owner]，跟着它进同一个
 * 全屏空间、始终在它之上，又不会压住别的应用；不抢键盘焦点，点按钮不会打断正在发给对方的按键。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TopOverlayWindow(
    owner: ComposeWindow,
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    var area by remember(owner) { mutableStateOf(owner.bounds) }
    DisposableEffect(owner) {
        val listener =
            object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    area = owner.bounds
                }

                override fun componentMoved(event: ComponentEvent) {
                    area = owner.bounds
                }
            }
        owner.addComponentListener(listener)
        area = owner.bounds
        onDispose { owner.removeComponentListener(listener) }
    }
    var size by remember { mutableStateOf(DpSize(1.dp, 1.dp)) }
    val state = rememberDialogState(size = size)
    LaunchedEffect(area, size) {
        state.size = size
        state.position = WindowPosition((area.x + (area.width - size.width.value) / 2).dp, area.y.dp)
    }
    // macOS 切换到全屏的动画还没结束时就显示，小窗口会留在原来的桌面里，全屏里看不到。等不到通知也不能一直不出来。
    var settled by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner) {
        withTimeoutOrNull(SETTLE_TIMEOUT_MILLIS) { while (!fullscreenSettled()) delay(SETTLE_POLL_MILLIS) }
        settled = true
    }
    val open = visible && settled
    // 0 为完全收在上边之外。收起后连窗口一起隐藏，那一块才点得到下面的画面。
    val shown = remember { Animatable(0f) }
    val sliding by remember { derivedStateOf { shown.value > 0f } }
    DialogWindow(
        onCloseRequest = {},
        state = state,
        visible = open || sliding,
        title = "",
        decoration = WindowDecoration.Undecorated(),
        transparent = true,
        resizable = false,
        focusable = false,
        modalityType = DialogModalityType.Modeless,
    ) {
        LaunchedEffect(window) {
            // 显示出来以后才有系统的窗口；这时工具栏还没滑下来，挪动看不出来。
            while (!window.isShowing) delay(SHOWING_POLL_MILLIS)
            stickToTopOf(window.windowHandle, owner.windowHandle)
        }
        LaunchedEffect(open) { shown.animateTo(if (open) 1f else 0f, tween(SLIDE_MILLIS)) }
        val density = LocalDensity.current
        Box(
            modifier =
                Modifier
                    .wrapContentSize(Alignment.TopCenter, unbounded = true)
                    .widthIn(max = area.width.dp)
                    .onSizeChanged { size = with(density) { DpSize(ceil(it.width / this.density).dp, ceil(it.height / this.density).dp) } }
                    .graphicsLayer { translationY = (shown.value - 1f) * this.size.height },
        ) {
            content()
        }
    }
}

private const val SLIDE_MILLIS = 180
private const val SHOWING_POLL_MILLIS = 5L
private const val SETTLE_POLL_MILLIS = 30L
private const val SETTLE_TIMEOUT_MILLIS = 3_000L
