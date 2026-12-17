package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.go.rc.core.engine.DesktopVideoLayer
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.InputSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Canvas
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyBoundsListener
import java.awt.event.HierarchyEvent

// 桌面：SwingPanel 承载重量级 AWT Canvas，经 JAWT 取得原生渲染目标（docs/02 §3.4）：
// macOS 在窗口根图层里挂一个 CALayer，Windows 直接用 Canvas 自己的 HWND。
// 键鼠事件也由这个 Canvas 接收（重量级组件上 Compose 收不到指针事件），交给 RemoteInputForwarder 转发。
// Compose Desktop 的组合与 AWT 回调都在事件线程上，这里不需要额外同步。
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    modifier: Modifier,
) {
    val canvas = remember { RemoteVideoCanvas() }
    DisposableEffect(canvas, peer) {
        canvas.bind(peer)
        onDispose { canvas.bind(null) }
    }
    DisposableEffect(canvas, input) {
        canvas.forwarder.sender = input
        onDispose { canvas.forwarder.sender = null }
    }
    // 输入坐标按画面的实际显示区域换算，需要远端分辨率；分辨率很少变化，低频读取引擎统计即可。
    LaunchedEffect(peer, input) {
        if (peer == null || input == null) return@LaunchedEffect
        while (true) {
            val stats = withContext(Dispatchers.Default) { peer.videoStats() }
            canvas.forwarder.videoWidth = stats.width
            canvas.forwarder.videoHeight = stats.height
            delay(VIDEO_SIZE_POLL_MILLIS)
        }
    }
    SwingPanel(factory = { canvas }, modifier = modifier)
}

private const val VIDEO_SIZE_POLL_MILLIS = 500L

/** addNotify 时挂上原生图层、removeNotify 时摘下；位置随组件及其祖先的移动、缩放更新。 */
private class RemoteVideoCanvas : Canvas() {
    private var layer: DesktopVideoLayer? = null
    private var peer: RtcPeer? = null
    val forwarder = RemoteInputForwarder(this)

    init {
        background = java.awt.Color.BLACK
        // 接收键盘：点击画面后取得焦点；Tab 等焦点切换键也转发给被控端；关闭输入法，按键原样转发由对方输入法处理。
        isFocusable = true
        focusTraversalKeysEnabled = false
        enableInputMethods(false)
        addMouseListener(forwarder)
        addMouseMotionListener(forwarder)
        addMouseWheelListener(forwarder)
        addKeyListener(forwarder)
        addFocusListener(forwarder)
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
        if (handle != null) peer?.setVideoRenderTarget(0)
        peer = next
        if (handle != null) next?.setVideoRenderTarget(handle)
    }

    override fun addNotify() {
        super.addNotify()
        val attached = DesktopVideoLayer.attach(this) ?: return
        layer = attached
        peer?.setVideoRenderTarget(attached.handle)
    }

    override fun removeNotify() {
        layer?.let {
            peer?.setVideoRenderTarget(0)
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
