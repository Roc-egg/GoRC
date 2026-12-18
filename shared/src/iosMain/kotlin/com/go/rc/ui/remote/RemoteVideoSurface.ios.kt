package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorDrawing
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.readValue
import kotlinx.coroutines.flow.StateFlow
import platform.CoreGraphics.CGRectZero
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIView

// iOS（B8 主控端）：画面视图自己的 CALayer 交给引擎，引擎在里面挂一个 AVSampleBufferDisplayLayer，VideoToolbox 解码后直接送显示
// （docs/02 §3.2），帧不经过 Kotlin。触摸交给上层 Compose 的手势层（视图不参与交互）；画面的放置、缩放与平移由共享的
// TouchRemoteView 改视图的布局位置完成，iOS 的 CALayer 不会自动跟随父图层尺寸，所以在 layoutSubviews 里调整子图层。
@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    modifier: Modifier,
) {
    val view = remember { RemoteVideoView() }
    DisposableEffect(view, peer) {
        peer?.setVideoRenderTarget(view.layer.objcPtr().toLong())
        onDispose { peer?.setVideoRenderTarget(0) }
    }
    UIKitView(
        factory = { view },
        modifier = modifier,
        properties = UIKitInteropProperties(interactionMode = null),
    )
}

/** 移动端总是在画面上叠加绘制远端光标（触控板模式下本机没有指针，docs/04 §7）。 */
actual val remoteCursorDrawing: CursorDrawing = CursorDrawing.ALWAYS

actual val touchRemote: Boolean = true

/** 引擎挂上的显示子图层随视图尺寸铺满（iOS 的 CALayer 没有 autoresizingMask）。 */
@OptIn(ExperimentalForeignApi::class)
private class RemoteVideoView : UIView(frame = CGRectZero.readValue()) {
    init {
        backgroundColor = UIColor.blackColor
        userInteractionEnabled = false
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        layer.sublayers?.forEach { (it as? CALayer)?.setFrame(bounds) }
        CATransaction.commit()
    }
}
