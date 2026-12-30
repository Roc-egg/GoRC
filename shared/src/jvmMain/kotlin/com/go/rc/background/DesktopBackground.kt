package com.go.rc.background

import com.go.rc.BackgroundHost
import com.go.rc.core.log.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.Desktop
import java.awt.desktop.AppReopenedListener
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException

/**
 * 桌面：关闭窗口只是收起，应用在后台继续运行（ADR-038）。收起之后要有地方能再打开、也能真正退出：
 * macOS 是程序坞图标与 ⌘Q，Windows 与 Linux 是托盘图标；没有托盘的 Linux 桌面不收起，照旧退出。
 */
class DesktopBackground internal constructor(
    startHidden: Boolean,
    /** 收起时告诉用户应用还在运行，只在第一次；macOS 的程序坞上看得到，不用说。 */
    private val explain: (() -> Unit)?,
    /** 说过一次的记号。 */
    private val explained: File?,
) : BackgroundHost {
    private val mutableShown = MutableStateFlow(!startHidden)
    override val windowShown: StateFlow<Boolean> = mutableShown.asStateFlow()

    private val mutableFront = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** 要把窗口显示到最前面；窗口本身由宿主操作。 */
    val frontRequests: Flow<Unit> = mutableFront.asSharedFlow()

    @Volatile
    private var keepRunning = true

    override fun setKeepRunning(keep: Boolean) {
        keepRunning = keep
    }

    override fun bringToFront() {
        mutableShown.value = true
        mutableFront.tryEmit(Unit)
    }

    /** 用户关闭窗口。返回 false 表示按设置应当退出应用。 */
    fun closeWindow(): Boolean {
        if (!keepRunning) return false
        mutableShown.value = false
        if (explain != null && firstTime()) explain.invoke()
        return true
    }

    /** 应当退出、但还有控制窗口开着（ADR-042）：主窗口先收起来。 */
    fun hide() {
        mutableShown.value = false
    }

    private fun firstTime(): Boolean =
        try {
            explained?.createNewFile() == true
        } catch (_: IOException) {
            false
        }

    companion object {
        /** 收起后没有办法再打开的桌面返回 null。[icon] 用作托盘图标，[quit] 退出应用。 */
        fun create(
            startHidden: Boolean,
            dataDirectory: String?,
            icon: BufferedImage,
            quit: () -> Unit,
        ): DesktopBackground? {
            if (System.getProperty("os.name").orEmpty().startsWith("Mac")) {
                return DesktopBackground(startHidden, explain = null, explained = null).also(::showWhenReopened)
            }
            var background: DesktopBackground? = null
            val tray = BackgroundTray.install(icon, open = { background?.bringToFront() }, quit = quit) ?: return null
            return DesktopBackground(startHidden, tray::explain, dataDirectory?.let { File(it, "background-explained") })
                .also { background = it }
        }

        /** 点程序坞图标，或再次打开应用。 */
        private fun showWhenReopened(background: DesktopBackground) {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
                Log.w("background") { "收不到程序坞的点击" }
                return
            }
            Desktop.getDesktop().addAppEventListener(AppReopenedListener { background.bringToFront() })
        }
    }
}
