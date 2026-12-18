package com.go.rc.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.CursorDrawing
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.RemoteCursor
import kotlinx.coroutines.flow.StateFlow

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
 *
 * [cursor] 为被控端的光标（docs/04 §7 光标分离），本平台按 [remoteCursorDrawing] 绘制：桌面把画面上的本机指针换成远端的形状。
 * 以 StateFlow 传入：位置每秒变化几十次，由平台实现只取自己需要的部分，不让整个会话页跟着重组。
 */
@Composable
expect fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    cursor: StateFlow<RemoteCursor?>,
    modifier: Modifier = Modifier,
)

/** 本平台主控端怎样绘制远端光标，经 `caps.drawsCursor` 告诉被控端（docs/04 §7）。 */
expect val remoteCursorDrawing: CursorDrawing

/**
 * 本平台的主控端用触屏操作（Android、iOS、鸿蒙，B8）：会话页改用 [TouchRemoteView]（触控板 / 直接触控、捏合缩放、
 * 软键盘与特殊按键），画面组件只负责显示。桌面为 false，键鼠由画面组件自己接收。
 */
expect val touchRemote: Boolean
