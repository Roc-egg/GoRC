package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.chunked.AuxAssembler
import com.go.rc.core.protocol.chunked.AuxCodec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer

/**
 * `gorc-aux` 通道（docs/03 §9.4）：剪贴板文本与光标形状共用。
 *
 * 接收端同一时间只拼一个对象，所以发送必须串行——一个对象的块全部发完才发下一个。[send] 与 [accept] 都只在
 * [PeerLink] 的事件循环里调用，自然串行；监听器只把原始块投进事件循环。
 * 不接收的一端（被控端没有授予剪贴板时）不调用 [listen]：根本不收这条通道上的数据（授权只在被控端执行，§8）。
 */
internal class AuxLink(
    peer: RtcPeer,
    maxObjectSize: Int,
) {
    private val channel: RtcDataChannel = peer.openChannel(DataChannelSpec.AUX)
    private val assembler = AuxAssembler(maxObjectSize)
    private var nextTransferId = 0L

    /** 两个方向都没有传到一半的对象：此时换掉连接不会丢剪贴板内容。 */
    val idle: Boolean get() = !assembler.receiving && channel.bufferedAmount == 0L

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
    ): Boolean {
        val id =
            transferId ?: nextTransferId.also {
                nextTransferId = (nextTransferId + 1) and 0xFFFF_FFFFL
            }
        return AuxCodec.split(kind, id, payload).all(channel::send)
    }

    /** 收到一块；拼出完整对象时返回它。格式不对的块与超过上限的对象丢弃。 */
    fun accept(bytes: ByteArray): AuxObject? = AuxCodec.decode(bytes)?.let(assembler::accept)
}
