package com.go.rc.background

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogModalityType
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.rememberDialogState
import com.go.rc.core.engine.stickToTopOf
import kotlinx.coroutines.delay
import java.awt.Dimension
import java.awt.Rectangle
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
    var size by remember { mutableStateOf(Dimension(1, 1)) }
    var overlay by remember { mutableStateOf<ComposeDialog?>(null) }
    // 直接设窗口的位置与大小，不经 DialogState：系统报来的旧大小晚到时，会把刚写进去、还没生效的盖掉，工具栏就成了一个点。
    // 放在主窗口的组合里：小窗口隐藏着的时候，它里面的界面不推进。
    LaunchedEffect(overlay, area, size) {
        overlay?.bounds = Rectangle(area.x + (area.width - size.width) / 2, area.y, size.width, size.height)
    }
    val open = visible && fullscreenSettled(fullscreen = true)
    // 0 为完全收在上边之外。收起后连窗口一起隐藏，那一块才点得到下面的画面。
    val shown = remember { Animatable(0f) }
    val sliding by remember { derivedStateOf { shown.value > 0f } }
    DialogWindow(
        onCloseRequest = {},
        state = rememberDialogState(size = DpSize(1.dp, 1.dp)),
        visible = open || sliding,
        title = "",
        decoration = WindowDecoration.Undecorated(),
        transparent = true,
        resizable = false,
        focusable = false,
        modalityType = DialogModalityType.Modeless,
    ) {
        SideEffect { overlay = window }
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
                    .onSizeChanged {
                        size =
                            with(density) { Dimension(ceil(it.width / this.density).toInt(), ceil(it.height / this.density).toInt()) }
                    }.graphicsLayer { translationY = (shown.value - 1f) * this.size.height },
        ) {
            content()
        }
    }
}

private const val SLIDE_MILLIS = 180
private const val SHOWING_POLL_MILLIS = 5L
