package com.go.rc.ui.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.go.rc.PictureOverlay
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.rtc.CodecDetails
import com.go.rc.core.session.link.LinkConnection
import com.go.rc.core.session.link.LinkLatency
import com.go.rc.core.session.link.PeerLink
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.SafetyDigits
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.remote_stat_available
import gorc.shared.generated.resources.remote_stat_bitrate
import gorc.shared.generated.resources.remote_stat_codec
import gorc.shared.generated.resources.remote_stat_decoded
import gorc.shared.generated.resources.remote_stat_encode_time
import gorc.shared.generated.resources.remote_stat_fps
import gorc.shared.generated.resources.remote_stat_hardware
import gorc.shared.generated.resources.remote_stat_latency
import gorc.shared.generated.resources.remote_stat_loss
import gorc.shared.generated.resources.remote_stat_picture
import gorc.shared.generated.resources.remote_stat_range
import gorc.shared.generated.resources.remote_stat_round_trip
import gorc.shared.generated.resources.remote_stat_seconds_ago
import gorc.shared.generated.resources.remote_stat_software
import gorc.shared.generated.resources.remote_stat_still
import gorc.shared.generated.resources.safety_number_label
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** 会话统计（docs/04 §11）：每秒采样一次解码帧数与延迟，保留最近一分钟的延迟画曲线。 */
@Stable
internal class SessionStats {
    /** 一秒内的解码帧数。 */
    var decodedFps by mutableIntStateOf(0)
        private set
    var width by mutableIntStateOf(0)
        private set
    var height by mutableIntStateOf(0)
        private set
    var latency by mutableStateOf<LinkLatency?>(null)
        private set

    /** 这一秒实际收到的视频码率；目标码率是上限，画面变化少时实际会低得多。 */
    var receivedKbps by mutableIntStateOf(0)
        private set

    /** 本机正在用的解码器；系统不说明时为 null。 */
    var decoder by mutableStateOf<CodecDetails?>(null)
        private set

    /** 最近一分钟每秒的延迟（毫秒），从旧到新；端到端延迟没有时是往返。 */
    val history = mutableStateListOf<Double>()

    /** 对端报告采集时刻时才有端到端延迟，旧版本只有往返。 */
    val endToEnd: Boolean get() = latency?.endToEndP50Millis != null

    suspend fun sample(
        link: PeerLink,
        generation: LinkConnection,
    ) {
        var last = generation.peer.videoStats().framesDecoded
        var lastBytes = generation.peer.videoDetails().bytesReceived
        var samples = 0
        while (true) {
            delay(SAMPLE_INTERVAL_MILLIS)
            val stats = generation.peer.videoStats()
            decodedFps = (stats.framesDecoded - last).toInt()
            width = stats.width
            height = stats.height
            last = stats.framesDecoded
            val details = generation.peer.videoDetails()
            receivedKbps = ((details.bytesReceived - lastBytes) * 8 / SAMPLE_INTERVAL_MILLIS).toInt().coerceAtLeast(0)
            lastBytes = details.bytesReceived
            decoder = details.decoder
            val next = link.latency()
            // 从只有往返变成有端到端延迟（时钟刚对齐）时换了一种量，旧的点不能接着画。
            if ((next?.endToEndP50Millis != null) != endToEnd) history.clear()
            latency = next
            // 刚连上的几秒里关键帧、解码器启动都算在内，数值大得多，画进曲线会把后面正常的部分压成一条直线。
            if (++samples <= WARM_UP_SAMPLES) continue
            (next?.endToEndP50Millis ?: next?.roundTripMillis)?.let { value ->
                history.add(value)
                if (history.size > HISTORY_SECONDS) history.removeAt(0)
            }
        }
    }
}

/** 连接期间持续采样：统计只是读计数，代价很小；断线重连后换成新的一代连接继续采。 */
@Composable
internal fun rememberSessionStats(
    link: PeerLink?,
    generation: LinkConnection?,
    connected: Boolean,
): SessionStats {
    val stats = remember(link) { SessionStats() }
    LaunchedEffect(stats, generation, connected) {
        if (link != null && generation != null && connected) stats.sample(link, generation)
    }
    return stats
}

/** 10 ms 以下保留一位小数（局域网往返常在 1 ms 上下），以上取整。 */
internal fun formatMillis(value: Double): String {
    if (value >= 10) return value.toLong().toString()
    val tenths = (value * 10).toLong()
    return "${tenths / 10}.${tenths % 10}"
}

/** 一位小数的 Mbps。 */
internal fun formatMbps(kbps: Int): String = "${kbps / 1000}.${kbps % 1000 / 100}"

/**
 * 帧率远低于目标，是不是因为画面本来就没怎么变：被控端只在画面变化时编新帧。编码一帧用不完一帧的时间，说明不是编码跟不上；
 * 本机解出的又与对方发出的差不多，说明也不是丢在路上。这时说明一句，免得把正常的低帧率当成卡顿。
 */
internal fun isMostlyStill(
    remote: ControlMessage.StreamStats?,
    decodedFps: Int,
    targetFps: Int?,
): Boolean {
    val encodeMicros = remote?.encodeMicros ?: return false
    if (targetFps == null || targetFps <= 0) return false
    return remote.encodedFps < targetFps * STILL_FPS_RATIO &&
        encodeMicros < 1_000_000 / targetFps * STILL_ENCODE_RATIO &&
        decodedFps >= remote.encodedFps - STILL_FPS_TOLERANCE
}

/** 触屏操作时的一行统计：延迟 · 解码帧率 · 实际码率。 */
internal fun statsLine(stats: SessionStats): String =
    listOfNotNull(
        stats.latency?.let { "${formatMillis(it.endToEndP50Millis ?: it.roundTripMillis)} ms" },
        "${stats.decodedFps} fps",
        "${formatMbps(stats.receivedKbps)} Mbps",
    ).joinToString(" · ")

/** 浮在画面上的统计，半透明深底，在什么画面上都看得清；触屏在左上角，桌面与浏览器在右上角。 */
@Composable
internal fun StatsOverlay(
    stats: SessionStats,
    video: ControlMessage.VideoState?,
    remote: ControlMessage.StreamStats?,
    safetyNumber: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .width(224.dp)
                .background(GoRcColors.Hud, RoundedCornerShape(PictureOverlay.CORNER_RADIUS.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
    ) { StatsContent(stats, video, remote, safetyNumber) }
}

@Composable
private fun StatsContent(
    stats: SessionStats,
    video: ControlMessage.VideoState?,
    remote: ControlMessage.StreamStats?,
    safetyNumber: String,
) {
    val label = GoRcColors.OnHudMuted
    val value = GoRcColors.OnHud
    var picked by remember(stats) { mutableStateOf<Int?>(null) }
    val index = picked?.takeIf { it in stats.history.indices }
    val secondsAgo = index?.let { stats.history.lastIndex - it } ?: 0
    val title =
        when {
            secondsAgo > 0 -> stringResource(Res.string.remote_stat_seconds_ago, secondsAgo)
            stats.endToEnd -> stringResource(Res.string.remote_stat_latency)
            else -> stringResource(Res.string.remote_stat_round_trip)
        }
    HintText(title, color = label)
    val shown = index?.let { stats.history[it] } ?: stats.latency?.let { it.endToEndP50Millis ?: it.roundTripMillis }
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumberText(shown?.let(::formatMillis) ?: "—", size = 34, weight = FontWeight.Medium, color = value)
        NumberText("ms", size = 14, color = label, modifier = Modifier.padding(bottom = 7.dp))
    }
    LatencyChart(stats.history, index, { picked = it }, label, Modifier.fillMaxWidth().height(58.dp))
    Row(modifier = Modifier.padding(top = 5.dp, bottom = 10.dp)) {
        HintText(stringResource(Res.string.remote_stat_range), Modifier.weight(1f), color = label)
        stats.latency?.endToEndP95Millis?.let { NumberText("P95 ${formatMillis(it)} ms", size = 12, color = label) }
    }

    @Composable
    fun line(
        name: String,
        text: String,
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = label)
            NumberText(text, size = 13, color = value)
        }
    }

    /** 编码或解码一栏：格式与硬件 / 软件，下面一行小字是编解码器的名称。软件的用醒目的颜色：多半就是卡顿、发热的原因。 */
    @Composable
    fun codecLine(
        name: String,
        hardware: Boolean?,
        device: String?,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = label)
                NumberText(codecName(video?.codec), size = 13, color = value)
                if (hardware != null) {
                    Text(
                        stringResource(if (hardware) Res.string.remote_stat_hardware else Res.string.remote_stat_software),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hardware) GoRcColors.HudGood else GoRcColors.HudWarning,
                    )
                }
            }
            if (!device.isNullOrBlank()) {
                // 名称是驱动给的，可能很长，也可能有数字字体里没有的字符。
                Text(
                    device,
                    style = MaterialTheme.typography.labelSmall,
                    color = label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    if (stats.endToEnd) {
        line(stringResource(Res.string.remote_stat_round_trip), stats.latency?.let { "${formatMillis(it.roundTripMillis)} ms" } ?: "—")
    }
    line(stringResource(Res.string.remote_stat_picture), if (stats.width > 0) "${stats.width}×${stats.height}" else "—")
    // 斜线后面是目标值；被控端还没报告编码参数（或版本较旧）时只有本机这一侧的数。
    line(stringResource(Res.string.remote_stat_fps), listOfNotNull(stats.decodedFps, video?.fps).joinToString(" / ") + " fps")
    if (isMostlyStill(remote, stats.decodedFps, video?.fps)) HintText(stringResource(Res.string.remote_stat_still), color = label)
    line(
        stringResource(Res.string.remote_stat_bitrate),
        listOfNotNull(stats.receivedKbps, video?.bitrateKbps).joinToString(" / ") { formatMbps(it) } + " Mbps",
    )
    codecLine(stringResource(Res.string.remote_stat_codec), remote?.hardware, remote?.encoder)
    remote?.encodeMicros?.let { line(stringResource(Res.string.remote_stat_encode_time), "${formatMillis(it / 1000.0)} ms") }
    codecLine(stringResource(Res.string.remote_stat_decoded), stats.decoder?.hardware, stats.decoder?.name)
    remote?.availableKbps?.let { line(stringResource(Res.string.remote_stat_available), "${formatMbps(it)} Mbps") }
    remote?.lossPermille?.let { line(stringResource(Res.string.remote_stat_loss), "${it / 10}.${it % 10}%") }
    HintText(stringResource(Res.string.safety_number_label), Modifier.padding(top = 10.dp, bottom = 3.dp), color = label)
    SafetyDigits(safetyNumber, groupsPerRow = 3, size = 13, color = value)
}

private fun codecName(codec: VideoCodec?): String =
    when (codec) {
        VideoCodec.H264 -> "H.264"
        VideoCodec.H265 -> "H.265"
        null -> "—"
    }

/** 延迟曲线，纵轴从 0 开始。鼠标移上去（或按住拖动）看那一秒的值，[picked] 为选中的点。 */
@Composable
private fun LatencyChart(
    history: List<Double>,
    picked: Int?,
    onPick: (Int?) -> Unit,
    axis: Color,
    modifier: Modifier,
) {
    Canvas(
        modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val x =
                        event.changes
                            .first()
                            .position.x
                    val leaving = event.type == PointerEventType.Exit || event.type == PointerEventType.Release
                    // 曲线靠右对齐：最右边是现在，左边还没有数据的地方不响应。
                    val slot = (x / size.width * (HISTORY_SECONDS - 1)).roundToInt()
                    onPick(if (leaving) null else (slot - (HISTORY_SECONDS - history.size)).takeIf { it >= 0 })
                }
            }
        },
    ) {
        val bottom = size.height - 1.dp.toPx()
        drawLine(axis.copy(alpha = 0.3f), Offset(0f, bottom), Offset(size.width, bottom), 1.dp.toPx())
        if (history.isEmpty()) return@Canvas
        val top = maxOf(history.max() * 1.15, MIN_CHART_MILLIS)

        fun at(index: Int) =
            Offset(
                size.width * (HISTORY_SECONDS - history.size + index) / (HISTORY_SECONDS - 1),
                (bottom * (1 - history[index] / top)).toFloat(),
            )
        val line = Path().apply { history.indices.forEach { i -> at(i).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } } }
        val area =
            Path().apply {
                addPath(line)
                lineTo(at(history.lastIndex).x, bottom)
                lineTo(at(0).x, bottom)
                close()
            }
        drawPath(area, Brush.verticalGradient(listOf(GoRcColors.DawnViolet.copy(alpha = 0.34f), GoRcColors.DawnViolet.copy(alpha = 0f))))
        val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawPath(line, Brush.horizontalGradient(listOf(GoRcColors.DawnBlue, GoRcColors.DawnViolet, GoRcColors.DawnPink)), style = stroke)
        val focus = at(picked?.takeIf { it in history.indices } ?: history.lastIndex)
        if (picked != null) drawLine(axis.copy(alpha = 0.5f), Offset(focus.x, 0f), Offset(focus.x, bottom), 1.dp.toPx())
        drawCircle(GoRcColors.DawnPink, 3.6.dp.toPx(), focus)
    }
}

private const val SAMPLE_INTERVAL_MILLIS = 1_000L

/** 判断“画面变化少”的界限（[isMostlyStill]）。 */
private const val STILL_FPS_RATIO = 0.7
private const val STILL_ENCODE_RATIO = 0.8
private const val STILL_FPS_TOLERANCE = 3

/** 每次建好连接后，前几次采样不进曲线（引擎按最近 2 秒的帧统计）。 */
private const val WARM_UP_SAMPLES = 3

/** 曲线显示的时长。 */
private const val HISTORY_SECONDS = 60

/** 纵轴上限至少这么多毫秒：局域网里零点几毫秒的抖动不该看起来像大起大落。 */
private const val MIN_CHART_MILLIS = 20.0
