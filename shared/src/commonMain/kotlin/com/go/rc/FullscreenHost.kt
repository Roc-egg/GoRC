package com.go.rc

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** 会话页的全屏（docs/01 §8.2），由宿主操作窗口或系统栏。 */
interface FullscreenHost {
    /** 现在是不是全屏；用户也可能用系统自己的办法进出（如 macOS 的绿色按钮）。 */
    val active: StateFlow<Boolean>

    /** 进入全屏。[portrait] 为对方的画面是竖着的，手机据此决定横过来还是保持竖屏；已经全屏时只调整方向。 */
    fun enter(portrait: Boolean)

    fun exit()

    /** 会话页出现或离开。macOS 只在会话页全屏时收起系统的菜单栏：别的页面没有自己的退出按钮，要靠它。 */
    fun onSessionShown(shown: Boolean) = Unit

    /** 用户按了进出全屏的快捷键（桌面）；只在有人收集时才拦下这个组合键，其他时候不占用。 */
    val toggles: Flow<Unit> get() = emptyFlow()

    /** 鼠标相对屏幕上边正中的位置（dp），决定工具栏什么时候出来；没有鼠标、不在这块屏幕上或窗口不在最前面时为 null。 */
    fun pointerFromTopCenter(): IntOffset? = null

    /** 把 [content] 悬浮在全屏画面的上边正中，[visible] 变化时滑下来或收回去，画面不动。只有桌面用到，触屏的工具栏本来就悬浮。 */
    @Composable
    fun TopOverlay(
        visible: Boolean,
        content: @Composable () -> Unit,
    ) = Unit
}
