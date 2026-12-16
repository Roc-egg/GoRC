package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.InputSender

// 本平台的视频接收还没有实现（ADR-023 先做 macOS），先占位。
@Composable
actual fun RemoteVideoSurface(
    peer: RtcPeer?,
    input: InputSender?,
    modifier: Modifier,
) {
    Box(modifier.background(Color.Black))
}
