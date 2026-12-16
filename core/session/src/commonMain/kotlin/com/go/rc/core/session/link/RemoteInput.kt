package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeCodec
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.protocol.realtime.RealtimeFrame
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource

/** 被控端输入注入的状态，被控提示条据此提示授权。 */
enum class InputStatus {
    /** 会话没有授予操控权限（仅查看），或本机是主控端。 */
    NOT_GRANTED,
    READY,

    /** 没有“辅助功能”等系统权限：已弹出系统授权，用户允许后自动生效。 */
    PERMISSION_REQUIRED,

    /** 本平台还不能被控制（ADR-023 先做 macOS）。 */
    UNSUPPORTED,
}

/**
 * 主控端的输入发送（docs/03 §9.1、§9.3）：指针移动走不可靠的 gorc-pointer（过时的位置不值得重传），
 * 按钮、滚轮、按键、文本走可靠有序的 gorc-input。坐标是远端画面上的归一化值 0–65535。
 *
 * 只在被控端授予 control 权限时创建；被控端仍会自行检查授权（§8），这里不是安全边界。
 * 发送不阻塞：通道未打开或连接已关闭时消息直接丢弃。
 */
@OptIn(ExperimentalAtomicApi::class)
class InputSender internal constructor(
    peer: RtcPeer,
) {
    private val input: RtcDataChannel = peer.openChannel(DataChannelSpec.INPUT)
    private val pointer: RtcDataChannel = peer.openChannel(DataChannelSpec.POINTER)
    private val inputSequence = AtomicInt(0)
    private val pointerSequence = AtomicInt(0)
    private val clock = TimeSource.Monotonic.markNow()

    /** 指针移动；[buttons] 为此刻按着的按钮位图（被控端以 gorc-input 上的按钮事件为准，见 [InputReceiver]）。 */
    fun pointerMove(
        x: Int,
        y: Int,
        buttons: Int,
    ) {
        // 发送缓冲积压时丢弃这次位置：下一次移动会带来更新的位置，排队只会增加延迟（docs/04）。
        if (pointer.bufferedAmount > POINTER_BACKLOG_BYTES) return
        pointer.send(encode(pointerSequence, RealtimeEvent.PointerMove(x, y, buttons)))
    }

    fun pointerButton(
        button: PointerButton,
        pressed: Boolean,
        x: Int,
        y: Int,
    ) {
        input.send(encode(inputSequence, RealtimeEvent.PointerButtonChange(button, pressed, x, y)))
    }

    /** 单位 1/120 格；[deltaY] > 0 向上（远离用户）滚，[deltaX] > 0 向右滚。超出 i16 的部分截断。 */
    fun wheel(
        deltaX: Int,
        deltaY: Int,
    ) {
        if (deltaX == 0 && deltaY == 0) return
        input.send(encode(inputSequence, RealtimeEvent.Wheel(deltaX.toI16(), deltaY.toI16())))
    }

    /** [usage] 为 USB HID 键盘页用法码，[modifiers] 为这次按键之后的修饰键位图（[com.go.rc.core.protocol.realtime.KeyModifiers]）。 */
    fun key(
        usage: Int,
        pressed: Boolean,
        repeat: Boolean,
        modifiers: Int,
    ) {
        input.send(encode(inputSequence, RealtimeEvent.Key(usage, pressed, repeat, modifiers)))
    }

    /** 输入法上屏的文字；超过单帧上限时按字符边界拆成多帧。 */
    fun text(text: String) {
        for (part in splitUtf8(text, RealtimeEvent.MAX_TEXT_BYTES)) {
            input.send(encode(inputSequence, RealtimeEvent.Text(part)))
        }
    }

    private fun encode(
        sequence: AtomicInt,
        event: RealtimeEvent,
    ): ByteArray =
        RealtimeCodec.encode(
            RealtimeFrame(
                sequence = sequence.fetchAndAdd(1) and 0xFFFF,
                timestampMs = clock.elapsedNow().inWholeMilliseconds and 0xFFFF_FFFFL,
                event = event,
            ),
        )

    private fun Int.toI16(): Int = coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

    private companion object {
        /** 指针通道的积压上限：约 500 个位置帧，正常网络下不会到达。 */
        const val POINTER_BACKLOG_BYTES = 8 * 1024L
    }
}

/**
 * 被控端的输入接收（docs/03 §8、§9.3）：只在会话授予 control 权限时由 [PeerLink] 创建，授权只在被控端执行。
 *
 * 数据通道回调在引擎线程上，解码后直接注入（几微秒），不经协程排队以免增加延迟。
 * 按钮状态以可靠通道上的按钮事件为准：不可靠通道上迟到的移动帧若带着旧的按钮位图，按它注入会重新按下已松开的按钮，
 * 所以移动帧里的 buttons 字段只作参考，注入时用这里记录的状态。
 */
@OptIn(ExperimentalAtomicApi::class)
internal class InputReceiver(
    private val injector: InputInjector,
    peer: RtcPeer,
) {
    private val input: RtcDataChannel = peer.openChannel(DataChannelSpec.INPUT)
    private val pointer: RtcDataChannel = peer.openChannel(DataChannelSpec.POINTER)
    private val buttons = AtomicInt(0)

    /** 不可靠通道上已处理的最大 sequence；-1 表示还没有收到。 */
    private val lastPointerSequence = AtomicInt(-1)

    fun attach() {
        input.setListener(listener { frame -> onInput(frame.event) })
        pointer.setListener(listener(::onPointer))
    }

    /** 停止接收并抬起仍按着的按钮与按键（会话结束、连接关闭时调用）。 */
    fun detach() {
        input.setListener(null)
        pointer.setListener(null)
        buttons.store(0)
        injector.releaseAll()
    }

    private fun onPointer(frame: RealtimeFrame) {
        // 不可靠无序通道：落后于已处理值的位置帧丢弃（16 位回绕比较）。
        while (true) {
            val last = lastPointerSequence.load()
            if (last >= 0 && !isNewer(frame.sequence, last)) return
            if (lastPointerSequence.compareAndSet(last, frame.sequence)) break
        }
        val event = frame.event as? RealtimeEvent.PointerMove ?: return
        injector.pointer(event.x, event.y, buttons.load())
    }

    private fun onInput(event: RealtimeEvent) {
        when (event) {
            is RealtimeEvent.PointerButtonChange -> {
                val mask = event.button.mask
                val updated = if (event.pressed) buttons.load() or mask else buttons.load() and mask.inv()
                buttons.store(updated)
                injector.pointer(event.x, event.y, updated)
            }

            is RealtimeEvent.Wheel -> {
                injector.wheel(event.deltaX, event.deltaY)
            }

            is RealtimeEvent.Key -> {
                injector.key(event.usage, event.pressed, event.modifiers)
            }

            is RealtimeEvent.Text -> {
                injector.text(event.text)
            }

            // 移动帧只走不可靠通道；相对移动与触控在移动端主控实现时再接入；光标位置是被控端发出的。
            else -> {}
        }
    }

    private fun listener(onFrame: (RealtimeFrame) -> Unit): DataChannelListener =
        object : DataChannelListener {
            override fun onOpen() = Unit

            override fun onBinary(bytes: ByteArray) {
                // 未知类型、长度不足的帧整帧忽略（docs/03 §9.3）。
                RealtimeCodec.decode(bytes)?.let(onFrame)
            }

            override fun onText(text: String) = Unit

            override fun onClosed() = Unit
        }
}

/** [sequence] 是否比 [last] 新（u16 回绕比较：向前差值在半圈以内）。 */
internal fun isNewer(
    sequence: Int,
    last: Int,
): Boolean {
    val delta = (sequence - last) and 0xFFFF
    return delta in 1..0x7FFF
}

/** 按 UTF-8 字节上限拆分文本，不拆开代理对。 */
internal fun splitUtf8(
    text: String,
    maxBytes: Int,
): List<String> {
    val parts = mutableListOf<String>()
    var start = 0
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val char = text[index]
        val width = if (char.isHighSurrogate() && index + 1 < text.length) 2 else 1
        val size =
            when {
                width == 2 -> 4
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                else -> 3
            }
        if (bytes + size > maxBytes && index > start) {
            parts += text.substring(start, index)
            start = index
            bytes = 0
        }
        bytes += size
        index += width
    }
    if (start < text.length) parts += text.substring(start)
    return parts
}
