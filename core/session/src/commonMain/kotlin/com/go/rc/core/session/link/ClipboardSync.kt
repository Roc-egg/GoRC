package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.protocol.chunked.AuxCodec
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.protocol.chunked.AuxReceipt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * 剪贴板同步（docs/03 §8、§9.4）：会话授予 clipboard 权限时双向同步文字与图片，经当前连接的 `gorc-aux` 分块发送（[AuxLink]）。
 * 跨重连保留：没发完的换了连接从头再发，发完的不会再发一遍。
 *
 * - 只同步会话期间新复制的内容：开始时记下当前剪贴板而不发送，不把会话前复制的东西（可能是密码）带给对方；
 * - 收到的内容写入本机剪贴板并记为已知，不会再发回去，两端不会来回弹；
 * - 对方能收图片时（ADR-043）按 [FileWindow] 控制在途的量：一张截图有十几 MB，一次塞进通道键鼠就要等它发完；
 * - 没有授予 clipboard 时 [PeerLink] 根本不创建它：不轮询，被控端也不接收 `gorc-aux`（授权只在被控端执行）；
 * - 内容不写日志（docs/05 §6）。
 *
 * [watch] 独占本机剪贴板的读写，其余都在 [PeerLink] 的事件循环里调用。
 */
internal class ClipboardSync(
    private val clipboard: ClipboardAccess,
    private val nowMicros: () -> Long,
    private val background: CoroutineDispatcher = Dispatchers.Default,
) {
    private val log = Logger("clipboard")

    /** 对方发来、等着写进本机的内容；只留最新的一份。 */
    private val received = Channel<ClipboardContent>(Channel.CONFLATED)

    private enum class PeerSupport {
        /** 这条连接上还没有收到对方的 `caps`：先不发。 */
        UNKNOWN,

        /** 旧版本：只收文本，而且一个对象的块要连续发完。 */
        TEXT_ONLY,

        IMAGES,
    }

    private class Outgoing(
        val kind: AuxKind,
        val bytes: ByteArray,
    ) {
        var transferId: Long? = null
        var sent = 0
        var acked = 0

        /** 单独记：空文本也要发一块（只有头）。 */
        var sentAll = false

        /** 每一块发完时的累计字节数与时刻，用来算往返。 */
        val marks = ArrayDeque<Pair<Int, Long>>()
    }

    // 以下只在事件循环里访问。
    private var support = PeerSupport.UNKNOWN
    private var outgoing: Outgoing? = null
    private var window = FileWindow()

    /** 没有发到一半的内容：此时换掉连接不用重发。 */
    val idle: Boolean get() = outgoing == null

    /** 换了连接：没发完的等对方说明能力后从头再发。 */
    fun bind() {
        support = PeerSupport.UNKNOWN
        window = FileWindow()
        outgoing?.apply {
            transferId = null
            sent = 0
            acked = 0
            sentAll = false
            marks.clear()
        }
    }

    /** 收到对方的 `caps`。 */
    fun onPeer(
        acceptsImages: Boolean,
        aux: AuxLink,
    ) {
        support = if (acceptsImages) PeerSupport.IMAGES else PeerSupport.TEXT_ONLY
        aux.acknowledging = acceptsImages
        pump(aux)
    }

    /** 本机复制了新的内容：没发完的旧内容不再发。 */
    fun onLocal(
        content: ClipboardContent,
        aux: AuxLink,
    ) {
        outgoing =
            when (content) {
                is ClipboardContent.Text -> Outgoing(AuxKind.CLIPBOARD_TEXT, content.text.encodeToByteArray())
                is ClipboardContent.Image -> Outgoing(AuxKind.CLIPBOARD_IMAGE, content.bytes)
            }.takeIf { it.kind != AuxKind.CLIPBOARD_TEXT || it.bytes.size <= MAX_TEXT_BYTES } ?: return
        pump(aux)
    }

    /** 对方收到了多少。 */
    fun onReceipt(
        bytes: ByteArray,
        aux: AuxLink,
    ) {
        val current = outgoing ?: return
        val receipt = AuxReceipt.decode(bytes)?.takeIf { it.transferId == current.transferId } ?: return
        if (receipt.received !in current.acked..current.sent) return
        current.acked = receipt.received.toInt()
        var sentAt: Long? = null
        while (current.marks.isNotEmpty() && current.marks.first().first <= current.acked) sentAt = current.marks.removeFirst().second
        val now = nowMicros()
        sentAt?.let { window.onAck(now - it, now) }
        pump(aux)
    }

    /** 对方发来的一份完整内容：交给 [watch] 写进本机。 */
    fun onRemote(obj: AuxObject) {
        val content =
            when (obj.kind) {
                AuxKind.CLIPBOARD_TEXT.code -> {
                    obj.data.takeIf { it.size <= MAX_TEXT_BYTES }?.let {
                        ClipboardContent.Text(
                            it.decodeToString(),
                        )
                    }
                }

                AuxKind.CLIPBOARD_IMAGE.code -> {
                    ClipboardContent.ofImage(obj.data).takeIf { clipboard.acceptsImages }
                }

                else -> {
                    null
                }
            }
        if (content == null) log.w { "丢弃对方发来的剪贴板内容：格式不对或太大" } else received.trySend(content)
    }

    private fun pump(aux: AuxLink) {
        val current = outgoing ?: return
        when (support) {
            PeerSupport.UNKNOWN -> {}

            PeerSupport.TEXT_ONLY -> {
                outgoing = null
                if (current.kind == AuxKind.CLIPBOARD_TEXT && aux.send(current.kind, current.bytes)) log.d { "已发送剪贴板文本" }
            }

            PeerSupport.IMAGES -> {
                val id = current.transferId ?: aux.nextId().also { current.transferId = it }
                while (!current.sentAll) {
                    if (current.sent - current.acked >= window.limit) {
                        window.onBlocked()
                        return
                    }
                    if (!aux.sendChunk(AuxCodec.chunk(current.kind, id, current.bytes, current.sent))) return
                    current.sent = minOf(current.sent + AuxCodec.MAX_CHUNK_DATA, current.bytes.size)
                    current.sentAll = current.sent == current.bytes.size
                    current.marks.addLast(current.sent to nowMicros())
                }
                if (current.marks.isEmpty()) {
                    outgoing = null
                    log.d { "已发送剪贴板${if (current.kind == AuxKind.CLIPBOARD_IMAGE) "图片" else "文本"}（${current.bytes.size / 1024} KB）" }
                }
            }
        }
    }

    /**
     * 盯着本机剪贴板（桌面系统没有跨平台的变化通知，每 500 ms 问一次），并把对方的内容写进来；读与写在同一个协程里，
     * 才分得清一次变化是自己写的还是用户复制的。[active] 为 false 时先不看，恢复后期间复制的照样发。
     * 剪贴板可能被别的程序短暂占用而阻塞，图片还要解码，所以放在后台线程。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun watch(
        active: () -> Boolean,
        onLocal: suspend (ClipboardContent) -> Unit,
    ) = withContext(background) {
        val reads = clipboard.canRead
        var seen = if (reads) clipboard.changeCount() else null
        var last = if (reads && !clipboard.readingPrompts) clipboard.read() else null
        var misses = 0
        while (true) {
            // 不用 withTimeoutOrNull：恰好在超时的那一刻收到的会丢。
            val remote =
                select {
                    received.onReceive { it }
                    if (reads) onTimeout(POLL_MILLIS) { null }
                }
            if (remote != null) {
                clipboard.write(remote)
                last = remote
                if (reads) seen = clipboard.changeCount()
                log.d { "已写入对方复制的${if (remote is ClipboardContent.Image) "图片" else "文本"}" }
                continue
            }
            if (!active()) continue
            val count = clipboard.changeCount()
            if (count != null && count == seen) continue
            val content = clipboard.read()
            if (content == null) {
                // 可能只是暂时被占用，再试几次；真的没有能同步的，就不再反复读它。
                misses += 1
                if (misses < MAX_MISSES) continue
            }
            misses = 0
            seen = count
            if (content == null || content == last) continue
            last = content
            onLocal(content)
        }
    }

    companion object {
        /** 剪贴板文本上限：1 MiB 足够任何正常的复制粘贴，更大的对象（日志、导出数据）不值得占用会话通道。 */
        const val MAX_TEXT_BYTES = 1024 * 1024

        private const val POLL_MILLIS = 500L
        private const val MAX_MISSES = 3
    }
}
