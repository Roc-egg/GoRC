@file:OptIn(ExperimentalForeignApi::class)

package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.interop.ArkUIView
import androidx.compose.ui.napi.js
import androidx.compose.ui.napi.jsFunction
import com.go.rc.core.log.Logger
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorDrawing
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.StateFlow
import platform.ArkGraphics2D.NativeWindow.OHNativeWindow
import platform.ArkGraphics2D.NativeWindow.OH_NativeWindow_CreateNativeWindowFromSurfaceId
import platform.ArkGraphics2D.NativeWindow.OH_NativeWindow_DestroyNativeWindow

// 鸿蒙（B8 主控端）：画面组件是 harmonyApp 里注册的 ArkTS 构建器（entry/src/main/ets/pages/RemoteVideo.ets）——一个 SURFACE
// 类型的 XComponent，经 Compose 的 ArkUIView 放进界面（与组件库自带的相机预览同一做法；C 接口建的原生节点在融合渲染下
// 没有可用的容器）。XComponent 加载后把 surfaceId 回调给这里，换成 OHNativeWindow 交给引擎，OH_VideoDecoder 解码直接
// 输出进去（docs/02 §3.3），帧不经过 Kotlin。组件不参与交互，触摸交给上层的手势层；放置、缩放与平移由共享的
// TouchRemoteView 改组件的布局位置完成。回调都在 ArkUI 主线程（也是 Compose 的线程）上。
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    modifier: Modifier,
) {
    val surface = remember { XComponentSurface() }
    DisposableEffect(surface, peer) {
        surface.bind(peer)
        onDispose { surface.bind(null) }
    }
    // 回调交给 ArkTS 时传 napi 值；JsFunction 本身要活到组件消失，之后释放。
    val onSurface = remember(surface) { jsFunction<Any, String, Unit> { id -> surface.onSurface(id) } }
    val onSurfaceGone = remember(surface) { jsFunction<Any, Unit> { surface.onSurfaceGone() } }
    DisposableEffect(surface) {
        onDispose {
            surface.onSurfaceGone()
            onSurface.dispose()
            onSurfaceGone.dispose()
        }
    }
    val parameter =
        remember(surface) {
            js {
                "onSurface"(onSurface.jsValue)
                "onSurfaceGone"(onSurfaceGone.jsValue)
            }
        }
    ArkUIView(
        name = REMOTE_VIDEO_BUILDER,
        modifier = modifier,
        parameter = parameter,
        interactive = false,
    )
}

/** 移动端总是在画面上叠加绘制远端光标（触控板模式下本机没有指针，docs/04 §7）。 */
actual val remoteCursorDrawing: CursorDrawing = CursorDrawing.ALWAYS

actual val touchRemote: Boolean = true

/** 与 RemoteVideo.ets 里 registerComposeInteropBuilder 的名字一致。 */
private const val REMOTE_VIDEO_BUILDER = "gorc_remote_video"

private val log = Logger("video")

/** XComponent 的窗口：在时交给当前连接，消失或换连接时摘下（引擎同步停止输出）再销毁。 */
private class XComponentSurface {
    private var window: CPointer<OHNativeWindow>? = null
    private var peer: RtcPeer? = null

    fun bind(next: RtcPeer?) {
        if (next === peer) return
        val target = window?.toLong() ?: 0L
        if (target != 0L) peer?.setVideoRenderTarget(0)
        peer = next
        if (target != 0L) next?.setVideoRenderTarget(target)
    }

    fun onSurface(surfaceId: String?) {
        onSurfaceGone()
        val id = surfaceId?.toULongOrNull() ?: return log.w { "XComponent 没有给出可用的 surfaceId" }
        val created =
            memScoped {
                val out = alloc<CPointerVar<OHNativeWindow>>()
                if (OH_NativeWindow_CreateNativeWindowFromSurfaceId(id, out.ptr) != 0) null else out.value
            } ?: return log.w { "无法由 surfaceId 取得窗口" }
        window = created
        peer?.setVideoRenderTarget(created.toLong())
    }

    fun onSurfaceGone() {
        val current = window ?: return
        window = null
        // 先让引擎停止往窗口输出（同步），再销毁窗口对象；引擎自己持有的引用随之释放。
        peer?.setVideoRenderTarget(0)
        OH_NativeWindow_DestroyNativeWindow(current)
    }
}
