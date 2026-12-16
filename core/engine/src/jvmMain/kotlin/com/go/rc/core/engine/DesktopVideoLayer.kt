package com.go.rc.core.engine

import java.awt.Component
import java.io.File
import javax.swing.SwingUtilities

private val isMacOs: Boolean =
    System
        .getProperty("os.name")
        .orEmpty()
        .lowercase()
        .startsWith("mac")

/** JAWT 桥（native/engine/src/platform/apple/jawt_layer_macos.mm），只在桌面 macOS 的引擎里注册。 */
internal object EngineJawt {
    /** 返回 +1 引用的 CALayer 指针，失败返回 0。 */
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
}

/**
 * 桌面远程画面的原生图层（docs/02 §3.4）：在 AWT 重量级组件所在窗口的根图层里放一个 CALayer，
 * 位置跟随组件；把 [handle] 交给 `RtcPeer.startVideoReceiver`，引擎就把解码后的画面直接渲染进去，视频帧不经过 Kotlin。
 *
 * 重量级图层盖在 Compose 内容之上（“空域”问题），工具栏不要叠放在画面区域里（Spike S3）。
 * 全部方法都要在 AWT 事件线程上调用（Compose Desktop 的界面线程就是它）。
 */
class DesktopVideoLayer private constructor(
    private val component: Component,
    /** 原生图层指针（macOS 为 CALayer *）。 */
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
         * 在 [component]（已 addNotify 的重量级组件，如 java.awt.Canvas）所在窗口挂一个图层。
         * 只有 macOS 支持（Windows 的 HWND 方案在 ADR-023 P4 实现）；不支持或失败返回 null。
         */
        fun attach(component: Component): DesktopVideoLayer? {
            if (!isMacOs) return null
            Engines.load() ?: return null
            val jawt = File(System.getProperty("java.home"), "lib/libjawt.dylib").absolutePath
            val handle = EngineJawt.attachLayer(component, jawt)
            if (handle == 0L) return null
            return DesktopVideoLayer(component, handle).also { it.updateBounds() }
        }
    }
}
