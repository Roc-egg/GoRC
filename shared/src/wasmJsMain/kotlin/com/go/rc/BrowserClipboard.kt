package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess

/**
 * Web 的剪贴板（docs/03 §9.4）：只写。`navigator.clipboard.readText()` 要用户授权，Firefox、Safari 每读一次都弹出
 * “粘贴”确认，不能用于会话里的轮询；所以只把对方复制的文本写进本机（以及首页“复制连接信息”），输入框里用系统粘贴。
 * 页面没有焦点或不是安全上下文（https、localhost）时写入会失败，静默忽略。
 */
class BrowserClipboard : ClipboardAccess {
    override val canRead: Boolean = false

    override fun readText(): String? = null

    override fun writeText(text: String) = jsWriteClipboard(text)
}

private fun jsWriteClipboard(text: String): Unit =
    js("{ if (globalThis.navigator && navigator.clipboard) navigator.clipboard.writeText(text).catch(() => {}); }")
