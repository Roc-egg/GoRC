package com.go.rc.core.session.link

import com.go.rc.core.protocol.chunked.AuxAssembler
import com.go.rc.core.protocol.chunked.AuxCodec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.protocol.chunked.AuxReceipt
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel

/**
 * `gorc-aux` 通道（docs/03 §9.4）：剪贴板与光标形状共用。
 *
 * 接收端给光标形状与剪贴板各留一个槽，两者的块可以交错；旧版本只有一个槽，发给它时一个对象的块要连续发完（[send]）。
 * 发送与 [accept] 都只在 [PeerLink] 的事件循环里调用，自然串行；监听器只把原始块投进事件循环。
 * 不接收的一端（被控端没有授予剪贴板时）不调用 [listen]：根本不收这条通道上的数据（授权只在被控端执行，§8）。
 */
internal class AuxLink(
    private val channel: RtcDataChannel,
) {
    private val shapes = AuxAssembler(MAX_SHAPE_BYTES)
    private val clipboard = AuxAssembler()
    private val receipts = AuxAssembler(MAX_RECEIPT_BYTES)
    private var nextTransferId = 0L

    /** 逐块告诉对方剪贴板收到了多少：对方声明了 `clipboardImages`，会据此限速。 */
    var acknowledging = false
    private var clipboardId: Long? = null
    private var clipboardBytes = 0L

    /** 两个方向都没有传到一半的对象：此时换掉连接不会丢剪贴板内容。 */
    val idle: Boolean get() = !shapes.receiving && !clipboard.receiving && channel.bufferedAmount == 0L

    fun listen(onChunk: (ByteArray) -> Unit) {
        channel.setListener(
            object : DataChannelListener {
                override fun onOpen() = Unit

                override fun onBinary(bytes: ByteArray) = onChunk(bytes)

                override fun onText(text: String) = Unit

                override fun onClosed() = Unit
            },
        )
    }

    fun detach() = channel.setListener(null)

    /**
     * 发一个对象。光标形状的 transferId 必须是它的 shapeId（主控端据此缓存，不必自己算哈希）；
     * 其他对象传 null，用自增编号。通道未打开时返回 false（整个对象没有发出）。
     */
    fun send(
        kind: AuxKind,
        payload: ByteArray,
        transferId: Long? = null,
    ): Boolean = AuxCodec.split(kind, transferId ?: nextId(), payload).all(channel::send)

    fun nextId(): Long = nextTransferId.also { nextTransferId = (it + 1) and 0xFFFF_FFFFL }

    /** 发 [AuxCodec.chunk] 切好的一块；通道未打开时返回 false。 */
    fun sendChunk(chunk: ByteArray): Boolean = channel.send(chunk)

    /** 收到一块；拼出完整对象时返回它。格式不对的块与超过上限的对象丢弃。 */
    fun accept(bytes: ByteArray): AuxObject? {
        val chunk = AuxCodec.decode(bytes) ?: return null
        return when (chunk.kind) {
            AuxKind.CURSOR_SHAPE.code -> {
                shapes.accept(chunk)
            }

            AuxKind.CLIPBOARD_RECEIVED.code -> {
                receipts.accept(chunk)
            }

            AuxKind.CLIPBOARD_TEXT.code, AuxKind.CLIPBOARD_IMAGE.code -> {
                if (chunk.transferId != clipboardId) {
                    clipboardId = chunk.transferId
                    clipboardBytes = 0
                }
                clipboardBytes += chunk.data.size
                val complete = clipboard.accept(chunk)
                if (acknowledging) send(AuxKind.CLIPBOARD_RECEIVED, AuxReceipt(chunk.transferId, clipboardBytes).encode())
                if (chunk.last) clipboardId = null
                complete
            }

            // 未知类型忽略（docs/03 §2 只追加）。
            else -> {
                null
            }
        }
    }

    private companion object {
        /** 光标形状：头加上最大的像素（docs/03 §9.4）。 */
        const val MAX_SHAPE_BYTES = 8 + CursorShape.MAX_SIDE * CursorShape.MAX_SIDE * 4
        const val MAX_RECEIPT_BYTES = 64
    }
}
