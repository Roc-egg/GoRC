package com.go.rc.core.engine

import java.awt.Component
import java.io.File
import javax.swing.SwingUtilities

private val osName: String = System.getProperty("os.name").orEmpty().lowercase()

/**
 * 当前系统上 JAWT 库的位置（运行时库目录随 JRE 打包方式而定，引擎找不到已加载的模块时按此加载）；
 * 不支持原生画面的系统返回 null。
 */
private fun jawtLibraryPath(): String? {
    val javaHome = System.getProperty("java.home") ?: return null
    return when {
        osName.startsWith("mac") -> File(javaHome, "lib/libjawt.dylib").absolutePath
        osName.startsWith("windows") -> File(javaHome, "bin/jawt.dll").absolutePath
        osName.startsWith("linux") -> File(javaHome, "lib/libjawt.so").absolutePath
        else -> null
    }
}

/**
 * JAWT 桥（native/engine/src/platform/jawt_bridge.hpp）：macOS 实现在 apple/jawt_layer_macos.mm，
 * Windows 在 windows/jawt_hwnd_windows.cpp，Linux 在 linux/jawt_x11_linux.cpp，只在桌面引擎里注册。
 */
internal object EngineJawt {
    /** macOS 返回 +1 引用的 CALayer 指针，Windows 返回组件的 HWND，Linux 返回组件的 X11 窗口编号；失败返回 0。 */
    @JvmStatic external fun attachLayer(
        component: Component,
        jawtLibrary: String,
    ): Long

    @JvmStatic external fun setLayerBounds(
        layer: Long,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        visible: Boolean,
    )

    @JvmStatic external fun detachLayer(layer: Long)

    /** 只在 macOS 的引擎里注册。 */
    @JvmStatic external fun hideMenuBarInFullscreen(hidden: Boolean)

    /** 只在 macOS 的引擎里注册。 */
    @JvmStatic external fun isFullscreen(): Boolean

    /** 只在 macOS 的引擎里注册。 */
    @JvmStatic external fun bypassInputMethod(bypassed: Boolean)

    /** 只在 macOS 的引擎里注册。 */
    @JvmStatic external fun stickToTopOf(
        window: Long,
        owner: Long,
    )

    /** 只在 Windows 的引擎里注册。 */
    @JvmStatic external fun setBorderlessFullscreen(
        window: Long,
        fullscreen: Boolean,
    ): Boolean
}

/**
 * macOS：应用全屏时，系统的菜单栏与标题栏还要不要在鼠标碰到屏幕上边时滑出来（docs/01 §8.2）。
 * 窗口不在全屏时先记下，进入全屏后生效；其他系统没有这两条，什么也不做。
 */
fun hideMenuBarInFullscreen(hidden: Boolean) {
    if (!osName.startsWith("mac") || Engines.load() == null) return
    EngineJawt.hideMenuBarInFullscreen(hidden)
}

/**
 * macOS：窗口现在是不是全屏，进出的动画结束后才变；调用过 [hideMenuBarInFullscreen] 之后才知道。
 * 其他系统没有这段动画，为 null。
 */
fun nativeFullscreen(): Boolean? = if (!osName.startsWith("mac") || Engines.load() == null) null else EngineJawt.isFullscreen()

/**
 * macOS：远程画面取得、失去键盘焦点时调用，期间按键不经过本机的输入法。AWT 自己的 `enableInputMethods(false)` 在 macOS
 * 上拦不住候选条；其他系统上有效，这里什么也不做。
 */
fun bypassInputMethod(bypassed: Boolean) {
    if (!osName.startsWith("mac") || Engines.load() == null) return
    EngineJawt.bypassInputMethod(bypassed)
}

/**
 * macOS：让 [window] 的上边始终贴着 [owner] 的上边（都是 NSWindow 指针），不被系统挪到菜单栏下面。
 * 其他系统不会挪，什么也不做。
 */
fun stickToTopOf(
    window: Long,
    owner: Long,
) {
    if (!osName.startsWith("mac") || Engines.load() == null) return
    EngineJawt.stickToTopOf(window, owner)
}

/**
 * Windows：窗口（[window] 为它的 HWND）去掉边框、铺满所在的显示器，或恢复原样。返回 false 表示没有处理，其他系统总是这样，
 * 它们用 Compose 自己的全屏。Compose 在 Windows 上用的是独占全屏，不适合（原因见 borderless_window.cpp）。
 */
fun setBorderlessFullscreen(
    window: Long,
    fullscreen: Boolean,
): Boolean = osName.startsWith("windows") && Engines.load() != null && EngineJawt.setBorderlessFullscreen(window, fullscreen)

/**
 * 桌面远程画面的原生渲染目标（docs/02 §3.4），把 [handle] 交给 `RtcPeer.setVideoRenderTarget`，
 * 引擎就把解码后的画面直接渲染进去，视频帧不经过 Kotlin：
 * - macOS：在 AWT 重量级组件所在窗口的根图层里放一个 CALayer，位置跟随组件；
 * - Windows：组件自己的 HWND（重量级 Canvas 有独立子窗口），引擎在其上建交换链，位置由 AWT 管；
 * - Linux：组件自己的 X11 窗口（Wayland 会话里 AWT 运行在 XWayland 上），引擎画进去，位置由 AWT 管。
 *
 * 重量级图层盖在 Compose 内容之上（“空域”问题），工具栏不要叠放在画面区域里（Spike S3）。
 * 全部方法都要在 AWT 事件线程上调用（Compose Desktop 的界面线程就是它）。
 */
class DesktopVideoLayer private constructor(
    private val component: Component,
    /** 原生渲染目标（macOS 为 CALayer *，Windows 为 HWND，Linux 为 X11 窗口编号）。 */
    val handle: Long,
) {
    private var released = false
    private var lastBounds: List<Any>? = null

    /** 组件或其祖先移动、缩放、显隐时调用，把图层对齐到组件在根面板中的位置。 */
    fun updateBounds() {
        if (released) return
        val root = SwingUtilities.getRootPane(component) ?: return
        val location = SwingUtilities.convertPoint(component, 0, 0, root)
        // 根面板高度也参与换算（原生图层坐标原点在左下角），窗口只改高度时组件位置不变也要更新。
        val bounds = listOf(location.x, location.y, component.width, component.height, root.height, component.isShowing)
        // 一次布局会连续触发多个监听事件，相同位置不再重复下发。
        if (bounds == lastBounds) return
        lastBounds = bounds
        EngineJawt.setLayerBounds(handle, location.x, location.y, component.width, component.height, component.isShowing)
    }

    /** 从窗口移除图层；组件 removeNotify 之前调用。 */
    fun release() {
        if (released) return
        released = true
        EngineJawt.detachLayer(handle)
    }

    companion object {
        /**
         * 为 [component]（已 addNotify 的重量级组件，如 java.awt.Canvas）取得原生渲染目标。
         * 支持 macOS、Windows 与 Linux；其他系统或失败返回 null。
         */
        fun attach(component: Component): DesktopVideoLayer? {
            val jawt = jawtLibraryPath() ?: return null
            Engines.load() ?: return null
            val handle = EngineJawt.attachLayer(component, jawt)
            if (handle == 0L) return null
            return DesktopVideoLayer(component, handle).also { it.updateBounds() }
        }
    }
}
