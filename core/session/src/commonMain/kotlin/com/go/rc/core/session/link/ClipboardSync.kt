package com.go.rc.core.session.link

import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.chunked.AuxAssembler
import com.go.rc.core.protocol.chunked.AuxChunk
import com.go.rc.core.protocol.chunked.AuxCodec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.rtc.DataChannelListener
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer

/**
 * 本机剪贴板（只处理文本），由宿主提供（桌面为 AWT）。可从任意线程调用；读写失败不抛异常。
 */
interface ClipboardAccess {
    /** 当前剪贴板里的文本；没有文本或暂时读不到（如被别的程序占用）时为 null。 */
    fun readText(): String?

    /** 写入文本；失败时静默（不影响会话，本机下次复制仍会同步）。 */
    fun writeText(text: String)
}

/**
 * 文本剪贴板同步（docs/03 §8、§9.4）：会话授予 clipboard 权限时双向同步，经 `gorc-aux` 分块发送。
 *
 * - 只同步会话期间新复制的内容：开始时记下当前剪贴板而不发送，不把会话前复制的东西（可能是密码）带给对方；
 * - 收到的文本写入本机剪贴板并记为已知，轮询读到它时不会再发回去，两端不会来回弹；
 * - 没有授予 clipboard 时 [PeerLink] 根本不创建它：不挂监听器、不轮询，被控端收到的剪贴板数据直接丢弃（授权只在被控端执行）；
 * - 内容不写日志（docs/05 §6）。
 *
 * 不是线程安全的：除 [attach] 的监听器只投递原始块外，其余方法都在 [PeerLink] 的事件循环里调用。
 */
internal class ClipboardSync(
    peer: RtcPeer,
    private val clipboard: ClipboardAccess,
    private val onChunk: (ByteArray) -> Unit,
) {
    private val channel: RtcDataChannel = peer.openChannel(DataChannelSpec.AUX)
    private val assembler = AuxAssembler(MAX_TEXT_BYTES)
    private var nextTransferId = 0L

    /** 两端最近一次一致的剪贴板文本：本机读到的或刚从对方写入的。 */
    private var known: String? = null

    fun attach() {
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

    /** 会话开始时的剪贴板：只记下，不发送。对方的文本若已先到并写入，以它为准。 */
    fun remember(text: String?) {
        if (known == null) known = text
    }

    /** 轮询发现本机剪贴板变了：与已知内容不同才发送；超过上限的不同步。返回是否发出。 */
    fun onLocalText(text: String): Boolean {
        if (text == known) return false
        known = text
        val bytes = text.encodeToByteArray()
        if (bytes.size > MAX_TEXT_BYTES) return false
        val transferId = nextTransferId
        nextTransferId = (nextTransferId + 1) and 0xFFFF_FFFFL
        return AuxCodec.split(AuxKind.CLIPBOARD_TEXT, transferId, bytes).all(channel::send)
    }

    /** 对方发来一块；拼出完整的剪贴板文本时写入本机。返回是否写入。 */
    fun onRemoteChunk(bytes: ByteArray): Boolean {
        val chunk: AuxChunk = AuxCodec.decode(bytes) ?: return false
        val (kind, content) = assembler.accept(chunk) ?: return false
        // 光标形状等其他类型不归这里处理；剪贴板图片在 V1.x 支持。
        if (kind != AuxKind.CLIPBOARD_TEXT.code) return false
        val text = content.decodeToString()
        known = text
        clipboard.writeText(text)
        return true
    }

    companion object {
        /** 剪贴板文本上限：1 MiB 足够任何正常的复制粘贴，更大的对象（日志、导出数据）不值得占用会话通道。 */
        const val MAX_TEXT_BYTES = 1024 * 1024
    }
}
