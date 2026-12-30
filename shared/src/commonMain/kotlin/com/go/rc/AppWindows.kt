package com.go.rc

import androidx.compose.runtime.Composable

/**
 * 主窗口之外还能开别的窗口的平台（桌面，ADR-042）：控制窗口与文件窗口。手机与网页没有，会话占满整个界面。
 *
 * 窗口由宿主在应用这一层打开，不放在主窗口的界面里：主窗口收起后（ADR-038）它里面的界面不再推进，正在看的画面不能跟着停。
 */
interface AppWindows {
    /** 现在应当开着哪些：每次都给出完整的列表，按 [AppWindow.key] 认出是不是同一个。 */
    fun show(windows: List<AppWindow>)

    /** 把主窗口叫到最前面，它可能收起了。 */
    fun showMain()

    /** 左上角被系统窗口按钮占用的宽度（dp），界面铺到标题栏下面时才有；为 0 时上面是系统的标题栏。 */
    val controlsWidth: Int
}

class AppWindow(
    val key: Any,
    val kind: Kind,
    val title: String,
    /** 界面用的是深色：标题栏跟着变。 */
    val dark: Boolean,
    /** 每次变化都把窗口叫到最前面：它可能被别的窗口盖住了，也可能最小化了。 */
    val requests: Int,
    val onClose: () -> Unit,
    val content: @Composable (AppWindowScope) -> Unit,
) {
    enum class Kind { SESSION, FILES }
}

/** 窗口里的界面能用的宿主能力。 */
class AppWindowScope(
    val fullscreen: FullscreenHost?,
    val overlay: PictureOverlay?,
)
