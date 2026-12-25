package com.go.rc.ui.controlled

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import com.go.rc.PrivacyBackground
import com.go.rc.controlled.ImageChoice
import com.go.rc.controlled.PrivacyHost
import com.go.rc.ui.theme.GoRcTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

/** 桌面的隐私屏图片与绘制（ADR-034）；图片存在 [dataDir] 的 `privacy-screen.jpg`。 */
class DesktopPrivacyHost(
    dataDir: String,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
) : PrivacyHost {
    private val file = File(dataDir, IMAGE_FILE)
    private val mutableImage = MutableStateFlow<ImageBitmap?>(null)
    override val image: StateFlow<ImageBitmap?> = mutableImage.asStateFlow()

    /** 启动时就读好：会话开始要立即盖上，不能等读图。 */
    private val loading = scope.launch { if (file.isFile) mutableImage.value = decode(file)?.toComposeImageBitmap() }

    override suspend fun chooseImage(): ImageChoice {
        val source = pickFile() ?: return ImageChoice.CANCELLED
        return withContext(Dispatchers.IO) {
            val picture = decode(source) ?: return@withContext ImageChoice.UNREADABLE
            try {
                // 照片动辄几千万像素：缩到够 4K 显示器用，之后每次读取、绘制都快。
                val fitted = fit(picture)
                val bytes = fitted.encodeToData(EncodedImageFormat.JPEG, JPEG_QUALITY)?.bytes ?: return@withContext ImageChoice.UNREADABLE
                file.parentFile?.mkdirs()
                val temporary = File(file.path + ".tmp")
                temporary.writeBytes(bytes)
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                mutableImage.value = fitted.toComposeImageBitmap()
                ImageChoice.CHOSEN
            } catch (_: IOException) {
                ImageChoice.UNREADABLE
            }
        }
    }

    override suspend fun render(
        width: Int,
        height: Int,
        background: PrivacyBackground,
        text: String,
    ): ByteArray {
        loading.join()
        val picture = image.value
        return withContext(Dispatchers.Default) {
            // 尺寸都按宽度的比例算，与显示器的缩放无关，密度取 1 即可。
            val scene =
                ImageComposeScene(width, height, Density(1f)) {
                    GoRcTheme { PrivacyCoverContent(background, picture, text, Modifier.fillMaxSize()) }
                }
            try {
                val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                val bitmap = Bitmap().apply { allocPixels(info) }
                check(scene.render().readPixels(bitmap)) { "读不出隐私屏的像素" }
                checkNotNull(bitmap.readPixels(info, info.minRowBytes))
            } finally {
                scene.close()
            }
        }
    }

    private suspend fun pickFile(): File? =
        suspendCancellableCoroutine { continuation ->
            // 模态窗口：在事件线程上打开，期间事件照常派发。
            EventQueue.invokeLater {
                val dialog = FileDialog(null as Frame?, "", FileDialog.LOAD)
                dialog.setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in EXTENSIONS }
                dialog.isVisible = true
                val chosen = dialog.file?.let { File(dialog.directory, it) }
                dialog.dispose()
                continuation.resume(chosen)
            }
        }

    private fun decode(source: File): Image? =
        try {
            if (source.length() >
                MAX_FILE_BYTES
            ) {
                null
            } else {
                Image.makeFromEncoded(source.readBytes()).takeIf { it.width > 0 && it.height > 0 }
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null // 不是图片
        }

    /** 长边缩到 [MAX_SIDE] 以内，并垫上黑底：JPEG 没有透明，透明的 PNG 直接存会变成随机颜色。 */
    private fun fit(picture: Image): Image {
        val scale = (MAX_SIDE.toFloat() / max(picture.width, picture.height)).coerceAtMost(1f)
        val width = (picture.width * scale).roundToInt().coerceAtLeast(1)
        val height = (picture.height * scale).roundToInt().coerceAtLeast(1)
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.clear(BLACK)
        surface.canvas.drawImageRect(
            picture,
            Rect.makeWH(picture.width.toFloat(), picture.height.toFloat()),
            Rect.makeWH(width.toFloat(), height.toFloat()),
            FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
            null,
            true,
        )
        return surface.makeImageSnapshot()
    }

    private companion object {
        const val IMAGE_FILE = "privacy-screen.jpg"
        const val MAX_SIDE = 3840
        const val MAX_FILE_BYTES = 80L * 1024 * 1024
        const val JPEG_QUALITY = 90
        const val BLACK = 0xFF000000.toInt()
        val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
    }
}
