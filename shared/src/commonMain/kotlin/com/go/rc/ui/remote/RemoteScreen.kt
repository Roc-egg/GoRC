package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.go.rc.ConnectRequest
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.CaptureStateKind
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.session.link.LinkLatency
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.ui.components.QualityModeSelector
import com.go.rc.ui.components.label
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.remote_capture_consent
import gorc.shared.generated.resources.remote_capture_failed
import gorc.shared.generated.resources.remote_capture_permission
import gorc.shared.generated.resources.remote_capture_unavailable
import gorc.shared.generated.resources.remote_capture_unsupported
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.remote_displays
import gorc.shared.generated.resources.remote_keyboard
import gorc.shared.generated.resources.remote_link_connecting
import gorc.shared.generated.resources.remote_mode_direct
import gorc.shared.generated.resources.remote_mode_trackpad
import gorc.shared.generated.resources.remote_reconnecting
import gorc.shared.generated.resources.remote_safety_number
import gorc.shared.generated.resources.remote_secure_established
import gorc.shared.generated.resources.remote_stats
import gorc.shared.generated.resources.remote_stats_latency
import gorc.shared.generated.resources.remote_stats_line
import gorc.shared.generated.resources.remote_stats_pending
import gorc.shared.generated.resources.remote_stats_round_trip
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
 * 桌面上画面是重量级图层，会盖住叠放在同一区域的 Compose 内容，所以工具栏放在画面上方而不是悬浮在画面上（Spike S3），
 * 被控端有多块显示器时工具栏显示“显示器 1 2 …”（1 为主显示器，其余按桌面上从左到右，docs/04 §7），选中后画面与键鼠一起切换。
 * 统计也是工具栏下的一行而不是浮层：解码尺寸与帧率取本机统计，目标帧率与码率取被控端经 gorc-control 报告的编码参数。
 * [remotePlatform] 为 Android 时工具栏多出“返回 / 主页 / 最近任务”（全面屏手机没有这几个键，用鼠标很难划出系统手势）。
 * [viewOnly] 以被控端实际授予的权限为准（没有操控权限即为仅查看）。[link] 为 null 表示本机没有传输实现。
 */
@Composable
fun RemoteScreen(
    request: ConnectRequest,
    safetyNumber: String,
    remotePlatform: DevicePlatform,
    viewOnly: Boolean,
    link: PeerLink?,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    onDisconnect: () -> Unit,
) {
    val state by (link?.state ?: NoLink).collectAsState()
    val connected = state as? LinkState.Connected
    val reconnecting = state as? LinkState.Reconnecting
    // 重连（ADR-025）后换成新的连接：画面组件与统计都跟着当前这一代。
    val current = link?.current?.collectAsState()?.value
    val remoteVideo by (link?.remoteVideo ?: NoVideo).collectAsState()
    val remoteDisplays by (link?.remoteDisplays ?: NoDisplays).collectAsState()
    var firstFrame by remember(current) { mutableStateOf(false) }
    // 对方采集没有开始（多半是 macOS 没有屏幕录制权限）：画面区说明原因，不只给一块黑屏。
    val remoteCapture by (link?.remoteCapture ?: NoCapture).collectAsState()
    val captureProblem =
        when (remoteCapture) {
            // Android 每次都要对方在系统弹窗里允许，是正常的等待，不是缺权限。
            CaptureStateKind.PERMISSION_REQUIRED -> {
                if (remotePlatform == DevicePlatform.ANDROID) Res.string.remote_capture_consent else Res.string.remote_capture_permission
            }

            CaptureStateKind.UNSUPPORTED -> {
                Res.string.remote_capture_unsupported
            }

            CaptureStateKind.FAILED -> {
                Res.string.remote_capture_failed
            }

            CaptureStateKind.STREAMING, null -> {
                null
            }
        }?.takeIf { !firstFrame }
    var showStats by remember { mutableStateOf(false) }
    // 触屏主控（B8）：输入方式与软键盘。
    var touchMode by remember { mutableStateOf(TouchInputMode.TRACKPAD) }
    var keyboardRequests by remember { mutableIntStateOf(0) }
    val input = current?.input
    var decoded by remember(link) { mutableStateOf(DecodeSample()) }
    var latency by remember(link) { mutableStateOf<LinkLatency?>(null) }
    // 统计打开时每秒采样一次解码帧数（与被控端的目标帧率对照）与延迟（docs/04 §11）。
    LaunchedEffect(current, connected != null, showStats) {
        if (link == null || current == null || connected == null || !showStats) return@LaunchedEffect
        var last = current.peer.videoStats().framesDecoded
        while (true) {
            delay(STATS_INTERVAL_MILLIS)
            val stats = current.peer.videoStats()
            decoded = DecodeSample(fps = (stats.framesDecoded - last).toInt(), width = stats.width, height = stats.height)
            last = stats.framesDecoded
            latency = link.latency()
        }
    }
    // 解出第一帧之前在工具栏提示“等待画面”；统计只是读计数，轮询代价很小。
    LaunchedEffect(current, connected != null) {
        if (current == null || connected == null) return@LaunchedEffect
        while (!firstFrame) {
            firstFrame = current.peer.videoStats().framesDecoded > 0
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
                // 手机屏幕放不下整条工具栏：除“断开”外的部分可以横向滑动。
                Row(
                    modifier = if (touchRemote) Modifier.weight(1f).horizontalScroll(rememberScrollState()) else Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(request.target.label, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    if (viewOnly) {
                        Text(
                            stringResource(Res.string.remote_view_only_badge),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    val status =
                        when {
                            reconnecting != null -> stringResource(Res.string.remote_reconnecting, reconnecting.attempt.toString())
                            connected == null -> stringResource(Res.string.remote_link_connecting)
                            captureProblem != null -> stringResource(Res.string.remote_capture_unavailable)
                            !firstFrame -> stringResource(Res.string.remote_waiting_video)
                            else -> connected.path?.let { stringResource(it.label) }
                        }
                    if (status != null) {
                        Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!touchRemote) Box(modifier = Modifier.weight(1f))
                    if (touchRemote && input != null) {
                        TextButton(
                            onClick = {
                                touchMode = if (touchMode == TouchInputMode.TRACKPAD) TouchInputMode.DIRECT else TouchInputMode.TRACKPAD
                            },
                        ) {
                            Text(
                                stringResource(
                                    if (touchMode ==
                                        TouchInputMode.TRACKPAD
                                    ) {
                                        Res.string.remote_mode_trackpad
                                    } else {
                                        Res.string.remote_mode_direct
                                    },
                                ),
                            )
                        }
                        TextButton(onClick = { keyboardRequests += 1 }) { Text(stringResource(Res.string.remote_keyboard)) }
                        SpecialKeysButton(input)
                    }
                    if (remotePlatform == DevicePlatform.ANDROID && input != null) AndroidNavigationButtons(input)
                    remoteDisplays?.takeIf { it.displays.size > 1 }?.let { list ->
                        DisplaySelector(list, onSelect = { index -> link?.selectDisplay(index) })
                    }
                    QualityModeSelector(selected = qualityMode, onSelect = onQualityModeChange)
                    TextButton(onClick = { showStats = !showStats }) { Text(stringResource(Res.string.remote_stats)) }
                }
                TextButton(onClick = onDisconnect) { Text(stringResource(Res.string.remote_disconnect)) }
            }
        }
        if (showStats) {
            Surface(modifier = Modifier.fillMaxWidth(), tonalElevation = 3.dp) {
                Text(
                    listOfNotNull(statsLine(remoteVideo, decoded), latencyLine(latency)).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (connected != null && captureProblem != null) {
                // 对方不会有画面：不放画面组件（桌面的原生图层会盖住文字），只说明原因与对方该怎么做。
                Text(
                    stringResource(captureProblem),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Center).widthIn(max = 640.dp).padding(24.dp),
                )
            } else if (link != null && current != null && connected != null && touchRemote) {
                TouchRemoteView(
                    peer = current.peer,
                    input = current.input,
                    cursor = link.remoteCursor,
                    mode = touchMode,
                    remoteDisplayWidth = remoteDisplays?.let { it.displays.getOrNull(it.active)?.width },
                    modifier = Modifier.fillMaxSize(),
                )
                current.input?.let { RemoteKeyboard(it, keyboardRequests) }
            } else if (link != null && current != null && connected != null) {
                RemoteVideoSurface(
                    peer = current.peer,
                    input = current.input,
                    cursor = link.remoteCursor,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (reconnecting != null) {
                // 旧连接已关掉、新连接还没建好：画面区域只显示重连提示，输入随之暂停。
                Text(
                    stringResource(Res.string.remote_reconnecting, reconnecting.attempt.toString()),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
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

/** 被控端的显示器：按序号显示（1 为主显示器），当前看的那块选中。 */
@Composable
private fun DisplaySelector(
    list: ControlMessage.DisplayList,
    onSelect: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(Res.string.remote_displays),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow {
            list.displays.forEachIndexed { position, display ->
                SegmentedButton(
                    selected = display.index == list.active,
                    onClick = { if (display.index != list.active) onSelect(display.index) },
                    shape = SegmentedButtonDefaults.itemShape(position, list.displays.size),
                ) {
                    Text("${display.index + 1}")
                }
            }
        }
    }
}

/** 一秒内的解码帧数与最近一次解码输出的尺寸。 */
private data class DecodeSample(
    val fps: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
)

/** 例：`H.264 · 1920×1080 · 解码 59 fps · 目标 60 fps · 27.0 Mbps`；被控端还没报告编码参数时只显示本机解码情况。 */
@Composable
private fun statsLine(
    video: ControlMessage.VideoState?,
    decoded: DecodeSample,
): String {
    val size = if (decoded.width > 0) "${decoded.width}×${decoded.height}" else "—"
    if (video == null) return stringResource(Res.string.remote_stats_pending, size, decoded.fps.toString())
    val codec =
        when (video.codec) {
            VideoCodec.H264 -> "H.264"
            VideoCodec.H265 -> "H.265"
        }
    val mbps = "${video.bitrateKbps / 1000}.${video.bitrateKbps % 1000 / 100}"
    return stringResource(Res.string.remote_stats_line, codec, size, decoded.fps.toString(), video.fps.toString(), mbps)
}

/** 例：`延迟 18 ms（P95 24）· 往返 2 ms`；对端不报告采集时刻（旧版本）时只有往返，还没有完成时钟对齐时为 null。 */
@Composable
private fun latencyLine(latency: LinkLatency?): String? {
    latency ?: return null
    val roundTrip = formatMillis(latency.roundTripMillis)
    val p50 = latency.endToEndP50Millis
    val p95 = latency.endToEndP95Millis
    if (p50 == null || p95 == null) return stringResource(Res.string.remote_stats_round_trip, roundTrip)
    return stringResource(Res.string.remote_stats_latency, formatMillis(p50), formatMillis(p95), roundTrip)
}

/** 10 ms 以下保留一位小数（局域网往返常在 1 ms 上下），以上取整。 */
private fun formatMillis(value: Double): String {
    if (value >= 10) return value.toLong().toString()
    val tenths = (value * 10).toLong()
    return "${tenths / 10}.${tenths % 10}"
}

/** 没有传输实现时的固定状态。 */
private val NoLink: StateFlow<LinkState> = MutableStateFlow(LinkState.Connecting)

private val NoVideo: StateFlow<ControlMessage.VideoState?> = MutableStateFlow(null)

private val NoDisplays: StateFlow<ControlMessage.DisplayList?> = MutableStateFlow(null)

private val NoCapture: StateFlow<CaptureStateKind?> = MutableStateFlow(null)

private const val FIRST_FRAME_POLL_MILLIS = 250L

private const val STATS_INTERVAL_MILLIS = 1_000L
