package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.realtime.RealtimeCodec
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.protocol.realtime.RealtimeFrame
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.CursorSample
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** 主控端怎样绘制被控端的光标（docs/04 §7 光标分离），决定 `caps.drawsCursor`。 */
enum class CursorDrawing {
    /** 不绘制：被控端把光标画进画面。 */
    NONE,

    /**
     * 只在操控时绘制：桌面把本机系统光标换成远端的形状——本机指针就是远端指针，没有跟手延迟；
     * 仅查看时本机指针与远端无关，交给被控端画进画面。
     */
    WHILE_CONTROLLING,

    /** 总是绘制：在画面上按远端位置叠加（移动端），仅查看时也能看到对方指在哪里。 */
    ALWAYS,
}

/**
 * 被控端的一个光标形状（docs/03 §9.4）。[pixels] 为 RGBA8 预乘 alpha，按行从上到下，长度为 width × height × 4；
 * 尺寸是被控端显示器的物理像素，按那块显示器的缩放（[RemoteCursor.scale]）换算成逻辑尺寸。
 */
class CursorShape(
    val id: Long,
    val width: Int,
    val height: Int,
    val hotX: Int,
    val hotY: Int,
    val pixels: ByteArray,
) {
    companion object {
        const val MAX_SIDE = 256
        private const val HEADER = 8

        /** 解析形状对象；尺寸不在 1–256 内或长度不符时返回 null（对端数据按不可信输入处理）。 */
        fun decode(
            id: Long,
            bytes: ByteArray,
        ): CursorShape? {
            if (bytes.size < HEADER) return null

            fun u16(offset: Int) = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            val width = u16(0)
            val height = u16(2)
            if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE) return null
            if (bytes.size != HEADER + width * height * 4) return null
            return CursorShape(
                id = id,
                width = width,
                height = height,
                hotX = u16(4).coerceAtMost(width - 1),
                hotY = u16(6).coerceAtMost(height - 1),
                pixels = bytes.copyOfRange(HEADER, bytes.size),
            )
        }
    }
}

/**
 * 主控端看到的远端光标：坐标为相对正在看的显示器的归一化值 0–65535（与输入坐标同一套）；
 * [shape] 还没收到时为 null（用本机默认光标）；[scale] 为那块显示器的系统缩放（Retina 为 2），形状像素 ÷ scale 为逻辑尺寸。
 */
data class RemoteCursor(
    val x: Int,
    val y: Int,
    val visible: Boolean,
    val shape: CursorShape?,
    val scale: Float,
)

/**
 * 被控端发光标（docs/03 §9.3、§9.4）：在事件循环里约 60 次/秒调用 [tick]，位置变了才在 `gorc-cursor` 上发 CursorPosition，
 * 静止时每秒重发一次（不可靠通道可能丢掉最后一个位置）；出现没发过的形状编号时先经 `gorc-aux` 发形状对象。
 * 只在主控端声明 `drawsCursor` 后创建。
 */
internal class CursorSender(
    peer: RtcPeer,
    private val reader: CursorReader,
    private val aux: AuxLink,
) {
    private val channel: RtcDataChannel = peer.openChannel(DataChannelSpec.CURSOR)
    private val clock = TimeSource.Monotonic.markNow()
    private var sequence = 0
    private var last: CursorSample? = null
    private var lastSentAt = Duration.ZERO

    /** 已发给主控端的形状编号（主控端同样缓存这么多）；按插入顺序淘汰最早的。 */
    private val sentShapes = LinkedHashSet<Long>()

    fun tick(displayId: Long) {
        val sample = reader.state(displayId) ?: return
        if (sample.shapeId != 0L && sample.shapeId !in sentShapes) {
            val shape = reader.shape(sample.shapeId)
            if (shape != null && aux.send(AuxKind.CURSOR_SHAPE, shape, transferId = sample.shapeId)) {
                sentShapes += sample.shapeId
                if (sentShapes.size > MAX_REMOTE_SHAPES) sentShapes.remove(sentShapes.first())
            }
        }
        val now = clock.elapsedNow()
        if (sample == last && now - lastSentAt < CURSOR_KEEPALIVE) return
        // 积压说明链路已经跟不上：丢掉这次位置，下一次会带来更新的。
        if (channel.bufferedAmount > CURSOR_BACKLOG_BYTES) return
        val frame =
            RealtimeFrame(
                sequence = sequence,
                timestampMs = now.inWholeMilliseconds and 0xFFFF_FFFFL,
                event = RealtimeEvent.CursorPosition(sample.x, sample.y, sample.visible, sample.shapeId),
            )
        if (channel.send(RealtimeCodec.encode(frame))) {
            sequence = (sequence + 1) and 0xFFFF
            last = sample
            lastSentAt = now
        }
    }

    companion object {
        /** 静止时重发位置的间隔。 */
        val CURSOR_KEEPALIVE = 1.seconds

        /** 读光标的间隔（约 60 次/秒）：与常见显示器的刷新率一致，更快也看不出来。 */
        val TICK_INTERVAL = 16.milliseconds

        private const val CURSOR_BACKLOG_BYTES = 4 * 1024L
    }
}

/**
 * 主控端的远端光标状态：按 sequence 丢弃乱序到达的旧位置（u16 回绕比较），形状按编号缓存。
 * 不是线程安全的：在 [PeerLink] 的事件循环里使用。
 */
internal class RemoteCursorTracker {
    private val shapes = LinkedHashMap<Long, CursorShape>()
    private var lastSequence = -1
    private var position: RealtimeEvent.CursorPosition? = null

    /** 收到一帧光标位置；位置有更新时返回 true。 */
    fun onFrame(frame: RealtimeFrame): Boolean {
        val event = frame.event as? RealtimeEvent.CursorPosition ?: return false
        if (lastSequence >= 0 && !isNewer(frame.sequence, lastSequence)) return false
        lastSequence = frame.sequence
        if (event == position) return false
        position = event
        return true
    }

    /** 收到一个形状对象；正在用的就是这个形状时返回 true（需要刷新）。 */
    fun onShape(
        id: Long,
        bytes: ByteArray,
    ): Boolean {
        val shape = CursorShape.decode(id, bytes) ?: return false
        shapes.remove(id)
        shapes[id] = shape
        if (shapes.size > MAX_REMOTE_SHAPES) shapes.remove(shapes.keys.first())
        return position?.shapeId == id
    }

    /** 当前状态；还没收到位置时为 null。形状编号未知（还没到或已淘汰）时 shape 为 null。 */
    fun current(scale: Float): RemoteCursor? {
        val event = position ?: return null
        return RemoteCursor(event.x, event.y, event.visible, shapes[event.shapeId], scale)
    }
}

/** 主控端接收 `gorc-cursor`：帧在引擎线程上解码后交给 [onFrame]（投进事件循环）。 */
internal class CursorReceiver(
    peer: RtcPeer,
    private val onFrame: (RealtimeFrame) -> Unit,
) {
    private val channel: RtcDataChannel = peer.openChannel(DataChannelSpec.CURSOR)

    fun attach() {
        channel.setListener(
            object : DataChannelListener {
                override fun onOpen() = Unit

                override fun onBinary(bytes: ByteArray) {
                    RealtimeCodec.decode(bytes)?.let(onFrame)
                }

                override fun onText(text: String) = Unit

                override fun onClosed() = Unit
            },
        )
    }

    fun detach() = channel.setListener(null)
}

/** 两端各缓存的形状数量：常见程序用到的光标不超过十几种。 */
private const val MAX_REMOTE_SHAPES = 32
