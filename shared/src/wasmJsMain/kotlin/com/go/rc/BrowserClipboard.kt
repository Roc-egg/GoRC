package com.go.rc

import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import com.go.rc.ui.remote.toUint8Array

/**
 * Web 的剪贴板（docs/03 §9.4）：只写。`navigator.clipboard.readText()` 要用户授权，Firefox、Safari 每读一次都弹出
 * “粘贴”确认，不能用于会话里的轮询；所以只把对方复制的内容写进本机（以及首页“复制连接信息”），输入框里用系统粘贴。
 * 页面没有焦点或不是安全上下文（https、localhost）时写入会失败，静默忽略。
 */
class BrowserClipboard : ClipboardAccess {
    override val canRead: Boolean = false

    override val acceptsImages: Boolean = jsWritesImages()

    override fun readText(): String? = null

    override fun writeText(text: String) = jsWriteClipboard(text)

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
                jsWriteImage(content.bytes.toUint8Array(), content.header.format == ImageFormat.PNG)
            }
        }
        return true
    }
}

private fun jsWriteClipboard(text: String): Unit =
    js("{ if (globalThis.navigator && navigator.clipboard) navigator.clipboard.writeText(text).catch(() => {}); }")

private fun jsWritesImages(): Boolean =
    js("!!(globalThis.navigator && navigator.clipboard && navigator.clipboard.write && globalThis.ClipboardItem)")

/** 浏览器只接受 PNG，JPEG 经画布转一次。给 ClipboardItem 的是 Promise：Safari 要求在同一次调用里就开始写。 */
private fun jsWriteImage(
    bytes: JsAny,
    png: Boolean,
): Unit =
    js(
        """{
        const convert = async () => {
            const picture = await createImageBitmap(new Blob([bytes], { type: 'image/jpeg' }));
            const canvas = document.createElement('canvas');
            canvas.width = picture.width;
            canvas.height = picture.height;
            canvas.getContext('2d').drawImage(picture, 0, 0);
            return new Promise((done) => canvas.toBlob(done, 'image/png'));
        };
        const image = png ? Promise.resolve(new Blob([bytes], { type: 'image/png' })) : convert();
        navigator.clipboard.write([new ClipboardItem({ 'image/png': image })]).catch(() => {});
    }""",
    )
