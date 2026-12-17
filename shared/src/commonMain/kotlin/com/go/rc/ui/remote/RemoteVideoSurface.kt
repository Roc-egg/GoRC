package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.InputSender

/**
 * 远程画面区域（主控端）：原生引擎把解码后的画面直接渲染到平台视图，视频帧不经过 Kotlin（ADR-003）。
 *
 * 组件出现时把平台图层交给 [peer] 的视频接收器（`setVideoRenderTarget`），消失时摘下（接收与解码继续）；
 * 是否开始接收、何时停止由会话层决定。[peer] 为 null 时只显示黑色背景。
 *
 * 已实现：桌面 macOS（SwingPanel + JAWT 图层，ADR-023 P2）。其他平台暂为占位，随各自的视频实现补上（docs/02 §3）。
 * 桌面上画面是重量级图层，会盖住叠放在同一区域的 Compose 内容，工具栏不要放进画面区域（Spike S3）。
 *
 * [input] 不为 null 时（会话授予了操控权限）画面区域接收键鼠并转发给被控端（ADR-023 P3）：坐标按画面在区域内
 * 等比居中的实际位置换算成归一化值，按键按物理键位转发。已实现：桌面；其他平台随各自的输入方式（触控板模式等）补上。
 */
@Composable
expect fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    modifier: Modifier = Modifier,
)
