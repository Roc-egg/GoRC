package com.go.rc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Android 的系统剪贴板（docs/03 §9.4、ADR-043）。会话层每 500 ms 看一次，而 Android 12 起应用每读一次别的应用复制的内容
 * 系统就会提示“已粘贴”——所以先看这份内容是什么时候放进来的（读它不提示），变了才读一次。
 * 系统只让前台的应用看剪贴板，在后台时按没有变化处理，回到前台再补上。
 *
 * 图片在剪贴板里只能是一个地址：收到的写进缓存文件夹，经 FileProvider（清单里的 `.clipboard`）交给粘贴的应用。
 */
class AndroidClipboard(
    context: Context,
) : ClipboardAccess {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val images = File(app.cacheDir, "clipboard")

    @Volatile
    private var lastChange = 0L

    override val readingPrompts: Boolean get() = true

    override val acceptsImages: Boolean get() = true

    override fun changeCount(): Long {
        runCatching { manager.primaryClipDescription?.timestamp }.getOrNull()?.let { lastChange = it }
        return lastChange
    }

    /** 首页的“粘贴”：用户点的，直接读。 */
    override fun readText(): String? = item()?.text?.toString()

    override fun read(): ClipboardContent? {
        val item = item() ?: return null
        item.text
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let { return ClipboardContent.Text(it) }
        val uri = item.uri ?: return null
        val type = runCatching { app.contentResolver.getType(uri) }.getOrNull() ?: return null
        return if (type.startsWith("image/")) image(uri) else null
    }

    override fun writeText(text: String) = set(ClipData.newPlainText(LABEL, text))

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
                runCatching {
                    val previous = images.listFiles().orEmpty()
                    images.mkdirs()
                    // 每次换个名字：同一个地址，有的应用会拿缓存里的旧图。
                    val file =
                        File(images, "${System.currentTimeMillis()}.${if (content.header.format == ImageFormat.PNG) "png" else "jpg"}")
                    file.writeBytes(content.bytes)
                    set(
                        ClipData.newUri(
                            app.contentResolver,
                            LABEL,
                            FileProvider.getUriForFile(app, app.packageName + AUTHORITY_SUFFIX, file),
                        ),
                    )
                    previous.forEach(File::delete)
                }
            }
        }
        return true
    }

    private fun item(): ClipData.Item? = runCatching { manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) }.getOrNull()

    private fun set(clip: ClipData) {
        runCatching { manager.setPrimaryClip(clip) }
    }

    /** PNG、JPEG 原样用；别的格式（WebP、HEIC）与过大的转一次。 */
    private fun image(uri: Uri): ClipboardContent.Image? =
        runCatching {
            val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            ClipboardContent.ofImage(bytes)?.let { return it }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outWidth.toLong() * bounds.outHeight > ClipboardContent.MAX_PIXELS) return null
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            ClipboardContent.ofImage(bitmap.encode(Bitmap.CompressFormat.PNG, 100))
                ?: ClipboardContent.ofImage(bitmap.encode(Bitmap.CompressFormat.JPEG, JPEG_QUALITY))
        }.getOrNull()

    private fun Bitmap.encode(
        format: Bitmap.CompressFormat,
        quality: Int,
    ): ByteArray = ByteArrayOutputStream().also { compress(format, quality, it) }.toByteArray()

    private companion object {
        const val LABEL = "GoRC"
        const val AUTHORITY_SUFFIX = ".clipboard"
        const val JPEG_QUALITY = 92
    }
}
