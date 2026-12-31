package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIPasteboard
import platform.posix.memcpy

/**
 * iOS 的系统剪贴板（docs/03 §9.4、ADR-043）。iOS 14 起应用每读一次别的应用复制的内容都会提示“已从某应用粘贴”，会话层又每
 * 500 ms 看一次——所以先比较 changeCount（读它不会触发提示），变了才真正读一次。会话前复制的内容从不读取。
 * 只在主线程以外调用也安全（UIPasteboard 线程安全）。
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosClipboard(
    private val pasteboard: UIPasteboard = UIPasteboard.generalPasteboard,
) : ClipboardAccess {
    override val readingPrompts: Boolean get() = true

    override val acceptsImages: Boolean get() = true

    override fun changeCount(): Long = pasteboard.changeCount

    /** 首页的“粘贴”：用户点的，直接读。 */
    override fun readText(): String? = pasteboard.string

    override fun read(): ClipboardContent? {
        // 有没有文字、图片可以随便问，真正取内容时系统才提示。
        if (pasteboard.hasStrings) pasteboard.string?.takeIf { it.isNotBlank() }?.let { return ClipboardContent.Text(it) }
        if (!pasteboard.hasImages) return null
        return data(PNG) ?: data(JPEG) ?: pasteboard.image?.let { image ->
            // 相册里复制的多半是 HEIC，别的系统认不得。
            UIImageJPEGRepresentation(image, JPEG_QUALITY)?.let { ClipboardContent.ofImage(it.toByteArray()) }
        }
    }

    override fun writeText(text: String) {
        pasteboard.string = text
    }

    override fun write(content: ClipboardContent): Boolean {
        when (content) {
            // 只有桌面系统之间才复制粘贴文件（ADR-044）。
            is ClipboardContent.Files -> {
                return false
            }

            is ClipboardContent.Text -> {
                writeText(content.text)
            }

            is ClipboardContent.Image -> {
                val type = if (content.header.format == ImageFormat.PNG) PNG else JPEG
                pasteboard.setData(
                    content.bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = content.bytes.size.toULong()) },
                    type,
                )
            }
        }
        return true
    }

    private fun data(type: String): ClipboardContent.Image? =
        pasteboard.dataForPasteboardType(type)?.let {
            ClipboardContent.ofImage(it.toByteArray())
        }

    private fun NSData.toByteArray(): ByteArray {
        val size = length.toInt()
        if (size == 0) return ByteArray(0)
        return ByteArray(size).also { target -> target.usePinned { memcpy(it.addressOf(0), bytes, length) } }
    }

    private companion object {
        const val PNG = "public.png"
        const val JPEG = "public.jpeg"
        const val JPEG_QUALITY = 0.92
    }
}
