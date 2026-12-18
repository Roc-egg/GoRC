package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess
import platform.UIKit.UIPasteboard

/**
 * iOS 的系统剪贴板（docs/03 §9.4）。iOS 14 起应用每读一次别的应用复制的内容都会提示“已从某应用粘贴”，会话层又每 500 ms
 * 读一次——所以先比较 changeCount（读它不会触发提示），变了才真正读一次文字。会话开始时记下的是当时的 changeCount，
 * 会话前复制的内容从不读取。只在主线程以外调用也安全（UIPasteboard 线程安全）。
 */
class IosClipboard : ClipboardAccess {
    private val pasteboard = UIPasteboard.generalPasteboard
    private var seenChangeCount = pasteboard.changeCount

    @kotlin.concurrent.Volatile
    private var latest: String? = null

    override fun readText(): String? {
        val count = pasteboard.changeCount
        if (count != seenChangeCount) {
            seenChangeCount = count
            latest = pasteboard.string
        }
        return latest
    }

    override fun writeText(text: String) {
        latest = text
        pasteboard.string = text
        seenChangeCount = pasteboard.changeCount
    }
}
