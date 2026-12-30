package com.go.rc

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 把内容悬浮在远程画面上（docs/01 §8.2），画面的大小与位置不变。
 *
 * 桌面与浏览器的画面都盖在界面之上，叠放在同一区域的内容看不见（docs/02 §3.4、§3.6），要由宿主想办法露出来。
 * 触屏平台没有这个问题，直接叠放，不需要它。
 */
interface PictureOverlay {
    /**
     * [modifier] 决定位置，按普通内容参与布局；[fullscreen] 为窗口现在是不是全屏。
     * [content] 可能被放进别的窗口，也可能组合两份，不要依赖里面的状态。
     */
    @Composable
    fun Show(
        modifier: Modifier,
        fullscreen: Boolean,
        content: @Composable () -> Unit,
    )

    /** 悬浮的菜单，点到它以外的地方、窗口不再是当前窗口时调用 [onDismiss]。只有桌面用得到（ADR-042）。 */
    @Composable
    fun Menu(
        modifier: Modifier,
        onDismiss: () -> Unit,
        content: @Composable () -> Unit,
    ) = Show(modifier, fullscreen = false, content)

    companion object {
        /** 悬浮内容的圆角（dp）：浏览器按它在画面上留出一样的形状。 */
        const val CORNER_RADIUS = 20
    }
}
