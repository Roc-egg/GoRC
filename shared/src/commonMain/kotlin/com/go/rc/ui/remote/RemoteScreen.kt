package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.go.rc.ConnectRequest
import com.go.rc.core.model.QualityMode
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.ui.components.QualityModeSelector
import com.go.rc.ui.components.label
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.remote_link_connecting
import gorc.shared.generated.resources.remote_safety_number
import gorc.shared.generated.resources.remote_secure_established
import gorc.shared.generated.resources.remote_view_only_badge
import gorc.shared.generated.resources.remote_waiting_video
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource

/**
 * 远程会话页（docs/01-product-design.md §8.2）：顶部工具栏（设备码、链路、画质档位、断开）与下方的远程画面。
 *
 * 进入本页时端到端加密握手已经完成（[safetyNumber] 为双方身份的安全码）；[link] 在加密会话上建立 WebRTC 连接，
 * 核对 DTLS 指纹后画面由原生引擎直接渲染到平台图层（[RemoteVideoSurface]），视频帧不经过 Kotlin。
 * 桌面上画面是重量级图层，会盖住叠放在同一区域的 Compose 内容，所以工具栏放在画面上方而不是悬浮在画面上（Spike S3）。
 * [viewOnly] 以被控端实际授予的权限为准（没有操控权限即为仅查看）。[link] 为 null 表示本机没有传输实现。
 */
@Composable
fun RemoteScreen(
    request: ConnectRequest,
    safetyNumber: String,
    viewOnly: Boolean,
    link: PeerLink?,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    onDisconnect: () -> Unit,
) {
    val state by (link?.state ?: NoLink).collectAsState()
    val connected = state as? LinkState.Connected
    var firstFrame by remember(link) { mutableStateOf(false) }
    // 解出第一帧之前在工具栏提示“等待画面”；统计只是读计数，轮询代价很小。
    LaunchedEffect(link, connected != null) {
        if (link == null || connected == null) return@LaunchedEffect
        while (!firstFrame) {
            firstFrame = link.peer.videoStats().framesDecoded > 0
            if (!firstFrame) delay(FIRST_FRAME_POLL_MILLIS)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(GoRcColors.RemoteCanvas)) {
        Surface(modifier = Modifier.fillMaxWidth(), tonalElevation = 6.dp) {
            Row(
                modifier = Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(request.deviceIdText, style = MaterialTheme.typography.titleSmall)
                if (viewOnly) {
                    Text(
                        stringResource(Res.string.remote_view_only_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                val status =
                    when {
                        connected == null -> stringResource(Res.string.remote_link_connecting)
                        !firstFrame -> stringResource(Res.string.remote_waiting_video)
                        else -> connected.path?.let { stringResource(it.label) }
                    }
                if (status != null) {
                    Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box(modifier = Modifier.weight(1f))
                QualityModeSelector(selected = qualityMode, onSelect = onQualityModeChange)
                TextButton(onClick = onDisconnect) { Text(stringResource(Res.string.remote_disconnect)) }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (link != null && connected != null) {
                RemoteVideoSurface(peer = link.peer, input = link.input, modifier = Modifier.fillMaxSize())
            } else {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        stringResource(Res.string.remote_secure_established),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        stringResource(Res.string.remote_safety_number, safetyNumber),
                        color = Color.White.copy(alpha = 0.8f),
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(stringResource(Res.string.remote_link_connecting), color = Color.White.copy(alpha = 0.6f))
                }
            }
        }
    }
}

/** 没有传输实现时的固定状态。 */
private val NoLink: StateFlow<LinkState> = MutableStateFlow(LinkState.Connecting)

private const val FIRST_FRAME_POLL_MILLIS = 250L
