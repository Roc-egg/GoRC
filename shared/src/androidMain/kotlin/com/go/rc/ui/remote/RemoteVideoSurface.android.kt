package com.go.rc.ui.remote

import android.content.Context
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.go.rc.core.engine.AndroidVideoSurface
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorDrawing
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.coroutines.flow.StateFlow

// Android（B8 主控端）：SurfaceView 的 Surface 交给引擎，AMediaCodec 解码直接输出进去（docs/02 §3.1），帧不经过 Kotlin。
// SurfaceView 的画面在窗口下层由系统合成，Compose 的手势层与光标叠在它上面。画面按视频宽高比放置、缩放与平移由
// 共享的 TouchRemoteView 通过布局（而不是变换）完成：SurfaceView 对缩放变换的支持不可靠，改尺寸则总是对的。
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val view = remember { RemoteSurfaceView(context) }
    DisposableEffect(view, peer) {
        view.bind(peer)
        onDispose { view.bind(null) }
    }
    AndroidView(factory = { view }, modifier = modifier)
}

/** 移动端总是在画面上叠加绘制远端光标（触控板模式下本机没有指针，docs/04 §7）。 */
actual val remoteCursorDrawing: CursorDrawing = CursorDrawing.ALWAYS

/** Surface 建好时把 ANativeWindow 交给引擎，销毁前摘下（引擎同步停止往里输出）；换会话时同样。都在主线程上。 */
private class RemoteSurfaceView(
    context: Context,
) : SurfaceView(context),
    SurfaceHolder.Callback {
    private var peer: RtcPeer? = null
    private var hasSurface = false

    init {
        holder.addCallback(this)
    }

    fun bind(next: RtcPeer?) {
        if (next === peer) return
        if (hasSurface) peer?.setVideoRenderTarget(0)
        peer = next
        if (hasSurface) attach()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        hasSurface = true
        attach()
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        hasSurface = false
        peer?.setVideoRenderTarget(0)
    }

    private fun attach() {
        val target = peer ?: return
        val window = AndroidVideoSurface.acquire(holder.surface)
        if (window == 0L) return
        // 引擎自己持有一份引用，这里交出去就释放。
        target.setVideoRenderTarget(window)
        AndroidVideoSurface.release(window)
    }
}

actual val touchRemote: Boolean = true
