package com.go.rc.core.session.link

import com.go.rc.core.media.AssumedNetwork
import com.go.rc.core.media.EncoderTarget
import com.go.rc.core.media.QualityLimits
import com.go.rc.core.media.QualityPolicy
import com.go.rc.core.media.VideoSourceInfo
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.DisplayInfo
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoSenderState
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** 本机经 `caps` 告诉对方的信息（docs/03 §9.2）。 */
data class LocalCapabilities(
    val platform: DevicePlatform,
    /** 主控端屏幕刷新率：被控端据此限制帧率，不发主控端显示不出来的帧（docs/01 §6.2）。未知为 null。 */
    val displayRefreshRate: Int? = null,
    /** 主控端怎样绘制远端光标（docs/04 §7）；不绘制时被控端把光标画进画面。 */
    val cursor: CursorDrawing = CursorDrawing.NONE,
)

/**
 * `gorc-control` 通道（docs/03 §9.1、§9.2）：可靠有序的 JSON 文本。
 *
 * 回调在引擎线程上，这里只解码并交给 [onEvent]（[PeerLink] 投进自己的事件队列，按顺序处理）。
 * 对方是已认证的会话对端，但消息内容仍按不可信输入处理：解析失败、未知类型整条忽略（同一主版本内只追加类型，docs/03 §2）。
 *
 * 时钟对齐例外：被控端（[answersClockPing]）收到 clock-ping 当场在引擎线程上回 pong，主控端收到 pong 当场记下 t3，
 * 都不经事件队列——排队时间会算进往返、拉偏时钟偏差的估计。时间戳取引擎单调时钟（[clock]，与采集时间戳同源）。
 */
internal class ControlChannel(
    peer: RtcPeer,
    private val clock: () -> Long,
    private val answersClockPing: Boolean,
    private val onEvent: (ControlEvent) -> Unit,
) {
    private val channel: RtcDataChannel = peer.openChannel(DataChannelSpec.CONTROL)

    fun attach() {
        channel.setListener(
            object : DataChannelListener {
                override fun onOpen() = onEvent(ControlEvent.Opened)

                override fun onText(text: String) {
                    val receivedAt = clock()
                    when (val message = decodeControlMessage(text)) {
                        null -> {}

                        is ControlMessage.ClockPing -> {
                            if (answersClockPing) send(ControlMessage.ClockPong(message.t0, receivedAt, clock()))
                        }

                        is ControlMessage.ClockPong -> {
                            if (!answersClockPing) onEvent(ControlEvent.Pong(message, receivedAt))
                        }

                        else -> {
                            onEvent(ControlEvent.Received(message))
                        }
                    }
                }

                override fun onBinary(bytes: ByteArray) = Unit

                override fun onClosed() = Unit
            },
        )
    }

    fun detach() = channel.setListener(null)

    /** 通道未打开或连接已关闭时返回 false（消息丢弃）。 */
    fun send(message: ControlMessage): Boolean = channel.send(ProtocolJson.encodeToString(ControlMessage.serializer(), message))
}

internal sealed interface ControlEvent {
    data object Opened : ControlEvent

    class Received(
        val message: ControlMessage,
    ) : ControlEvent

    /** 主控端收到 clock-pong，[receivedAt] 为收到时的本机引擎时钟（t3）。 */
    class Pong(
        val pong: ControlMessage.ClockPong,
        val receivedAt: Long,
    ) : ControlEvent
}

/**
 * 时钟对齐（docs/03 §9.2）：主控端每 2 秒发一次 clock-ping。偏差 θ = ((t1 − t0) + (t2 − t3)) / 2（被控端时钟 − 本机时钟），
 * 往返 δ = (t3 − t0) − (t2 − t1)；取最近 8 个样本里往返最小的那个（排队、重传让往返变大的样本偏差也不准）。
 * 样本在事件循环里加入；[best] 可以从任意线程读。
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ClockSync {
    private val samples = ArrayDeque<ClockSample>()
    private val bestSample = AtomicReference<ClockSample?>(null)

    val best: ClockSample? get() = bestSample.load()

    /** 加入一个样本；时间戳不合理（对端时钟倒退、t3 早于 t0）时忽略并返回 false。 */
    fun add(
        pong: ControlMessage.ClockPong,
        t3: Long,
    ): Boolean {
        val roundTrip = (t3 - pong.t0) - (pong.t2 - pong.t1)
        if (t3 < pong.t0 || pong.t2 < pong.t1 || roundTrip < 0) return false
        val offset = ((pong.t1 - pong.t0) + (pong.t2 - t3)) / 2
        samples.addLast(ClockSample(offset, roundTrip))
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
        bestSample.store(samples.minBy { it.roundTripMicros })
        return true
    }

    private companion object {
        const val MAX_SAMPLES = 8
    }
}

/** 一次时钟对齐：[offsetMicros] 为被控端时钟 − 本机时钟，[roundTripMicros] 为控制通道往返。 */
data class ClockSample(
    val offsetMicros: Long,
    val roundTripMicros: Long,
)

/**
 * 主控端的链路延迟（统计行）：[roundTripMillis] 为控制通道往返；[endToEndP50Millis]、[endToEndP95Millis] 为最近 2 秒
 * 从被控端采集到本机解码交给显示的延迟（不含显示器扫描输出），对端不报告采集时刻时为 null。
 */
data class LinkLatency(
    val roundTripMillis: Double,
    val endToEndP50Millis: Double?,
    val endToEndP95Millis: Double?,
)

/** 解析一条控制消息；格式不对或类型未知返回 null。 */
internal fun decodeControlMessage(text: String): ControlMessage? =
    try {
        ProtocolJson.decodeFromString(ControlMessage.serializer(), text)
    } catch (_: IllegalArgumentException) {
        // SerializationException 是 IllegalArgumentException 的子类：JSON 不合法、缺字段、type 未知都在这里。
        null
    }

/**
 * 被控端的显示器列表 → `displays` 控制消息（docs/03 §9.2）：`index` 是在列表里的序号，[activeId] 为 0 表示主显示器。
 * 列表顺序由引擎给出（主显示器在前，其余从左到右）。
 */
internal fun displayListMessage(
    displays: List<DisplayDescriptor>,
    activeId: Long,
): ControlMessage.DisplayList {
    val active = displays.indexOfFirst { if (activeId == 0L) it.primary else it.id == activeId }.coerceAtLeast(0)
    return ControlMessage.DisplayList(
        displays = displays.mapIndexed { index, display -> display.toInfo(index) },
        active = active,
    )
}

private fun DisplayDescriptor.toInfo(index: Int) = DisplayInfo(index, name, width, height, refreshRate, scalePercent / 100f, primary)

/**
 * 刷新显示器列表：新取到的名称为空（macOS 读名称超时）时沿用上一次的名称，免得列表“变了”又发一遍。
 */
internal fun mergeDisplayNames(
    current: List<DisplayDescriptor>,
    previous: List<DisplayDescriptor>,
): List<DisplayDescriptor> =
    current.map { display ->
        if (display.name.isNotEmpty()) display else display.copy(name = previous.firstOrNull { it.id == display.id }?.name.orEmpty())
    }

/**
 * 被控端按主控端选的档位算编码目标（docs/04 §3）。引擎目前只实现 H.264，编码偏好暂不生效（H.265 随 Spike S2/S5 接入）；
 * 带宽估计（B6）接入前按链路类型取 [AssumedNetwork]。推流状态不完整时返回 null。
 */
internal fun videoTarget(
    quality: ControlMessage.SetQuality,
    state: VideoSenderState,
    viewerRefreshRate: Int?,
    path: ConnectionPath,
): EncoderTarget? {
    if (state.sourceWidth <= 0 || state.sourceHeight <= 0) return null
    return QualityPolicy.decide(
        mode = quality.mode,
        codec = VideoCodec.H264,
        source = VideoSourceInfo(state.sourceWidth, state.sourceHeight, state.refreshRate.coerceAtLeast(1)),
        // 负数的帧率上限按默认值处理：对端发来的数值不可信。
        limits =
            QualityLimits(
                maxFps = quality.maxFps.takeIf { it >= 0 } ?: FrameRateLimit.DEFAULT,
                viewerRefreshRate = viewerRefreshRate?.takeIf { it > 0 },
            ),
        network = AssumedNetwork.estimate(path),
        path = path,
    )
}
