package com.go.rc.core.session.link

import com.go.rc.core.protocol.chunked.AuxKind

/**
 * 本机剪贴板（只处理文本），由宿主提供（桌面为 AWT）。可从任意线程调用；读写失败不抛异常。
 */
interface ClipboardAccess {
    /**
     * 能否读取：鸿蒙读剪贴板要受限权限或用户点系统的“粘贴”控件，只能写（docs/03 §9.4）。为 false 时会话只把对方的
     * 文本写进本机、不轮询，首页也不显示“粘贴”按钮（输入框里用系统的粘贴即可）。
     */
    val canRead: Boolean get() = true

    /** 当前剪贴板里的文本；没有文本或暂时读不到（如被别的程序占用）时为 null。 */
    fun readText(): String?

    /** 写入文本；失败时静默（不影响会话，本机下次复制仍会同步）。 */
    fun writeText(text: String)
}

/**
 * 文本剪贴板同步（docs/03 §8、§9.4）：会话授予 clipboard 权限时双向同步，经当前连接的 `gorc-aux` 分块发送（[AuxLink]）。
 * 跨重连保留：已知文本是会话级状态，换了连接也不会把同一段文本再发一遍。
 *
 * - 只同步会话期间新复制的内容：开始时记下当前剪贴板而不发送，不把会话前复制的东西（可能是密码）带给对方；
 * - 收到的文本写入本机剪贴板并记为已知，轮询读到它时不会再发回去，两端不会来回弹；
 * - 没有授予 clipboard 时 [PeerLink] 根本不创建它：不轮询，被控端也不接收 `gorc-aux`（授权只在被控端执行）；
 * - 内容不写日志（docs/05 §6）。
 *
 * 不是线程安全的：都在 [PeerLink] 的事件循环里调用。
 */
internal class ClipboardSync(
    private val clipboard: ClipboardAccess,
) {
    /** 两端最近一次一致的剪贴板文本：本机读到的或刚从对方写入的。 */
    private var known: String? = null

    /** 会话开始时的剪贴板：只记下，不发送。对方的文本若已先到并写入，以它为准。 */
    fun remember(text: String?) {
        if (known == null) known = text
    }

    /** 轮询发现本机剪贴板变了：与已知内容不同才经 [aux] 发送；超过上限的不同步。返回是否发出。 */
    fun onLocalText(
        text: String,
        aux: AuxLink,
    ): Boolean {
        if (text == known) return false
        known = text
        val bytes = text.encodeToByteArray()
        if (bytes.size > MAX_TEXT_BYTES) return false
        return aux.send(AuxKind.CLIPBOARD_TEXT, bytes)
    }

    /** 对方发来的完整剪贴板文本（[AuxLink] 已拼好、大小已受上限约束）：写入本机。 */
    fun onRemoteText(bytes: ByteArray) {
        val text = bytes.decodeToString()
        known = text
        clipboard.writeText(text)
    }

    companion object {
        /** 剪贴板文本上限：1 MiB 足够任何正常的复制粘贴，更大的对象（日志、导出数据）不值得占用会话通道。 */
        const val MAX_TEXT_BYTES = 1024 * 1024
    }
}
