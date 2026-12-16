package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.go.rc.core.engine.DesktopVideoLayer
import com.go.rc.core.rtc.RtcPeer
import java.awt.Canvas
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyBoundsListener
import java.awt.event.HierarchyEvent

// 桌面：SwingPanel 承载重量级 AWT Canvas，经 JAWT 在窗口根图层里挂一个原生图层（docs/02 §3.4）。
// Compose Desktop 的组合与 AWT 回调都在事件线程上，这里不需要额外同步。
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    modifier: Modifier,
) {
    val canvas = remember { RemoteVideoCanvas() }
    DisposableEffect(canvas, peer) {
        canvas.bind(peer)
        onDispose { canvas.bind(null) }
    }
    SwingPanel(factory = { canvas }, modifier = modifier)
}

/** addNotify 时挂上原生图层、removeNotify 时摘下；位置随组件及其祖先的移动、缩放更新。 */
private class RemoteVideoCanvas : Canvas() {
    private var layer: DesktopVideoLayer? = null
    private var peer: RtcPeer? = null

    init {
        background = java.awt.Color.BLACK
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) = syncBounds()

                override fun componentMoved(event: ComponentEvent) = syncBounds()

                override fun componentShown(event: ComponentEvent) = syncBounds()

                override fun componentHidden(event: ComponentEvent) = syncBounds()
            },
        )
        addHierarchyBoundsListener(
            object : HierarchyBoundsListener {
                override fun ancestorMoved(event: HierarchyEvent) = syncBounds()

                override fun ancestorResized(event: HierarchyEvent) = syncBounds()
            },
        )
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) syncBounds()
        }
    }

    fun bind(next: RtcPeer?) {
        if (next === peer) return
        val handle = layer?.handle
        // 换会话或离开画面页：旧连接只摘下渲染目标，接收是否继续由会话层决定。
        if (handle != null) peer?.startVideoReceiver(0)
        peer = next
        if (handle != null) next?.startVideoReceiver(handle)
    }

    override fun addNotify() {
        super.addNotify()
        val attached = DesktopVideoLayer.attach(this) ?: return
        layer = attached
        peer?.startVideoReceiver(attached.handle)
    }

    override fun removeNotify() {
        layer?.let {
            peer?.startVideoReceiver(0)
            it.release()
        }
        layer = null
        super.removeNotify()
    }

    // 画面在原生图层里，AWT 不画任何东西，避免闪烁。
    override fun paint(graphics: Graphics) = Unit

    override fun update(graphics: Graphics) = Unit

    private fun syncBounds() {
        layer?.updateBounds()
    }
}
