package com.go.rc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/** Android 剪贴板的图片（ADR-043）：经清单里的 FileProvider 真的写进去、读出来。会改写剪贴板，只在模拟器上跑。 */
@RunWith(AndroidJUnit4::class)
class ClipboardInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val clipboard = AndroidClipboard(context)

    /** 系统只让前台的应用读剪贴板，测试没有界面，借用 shell 的权限。 */
    @Before
    fun allowReading() = instrumentation.uiAutomation.adoptShellPermissionIdentity(READ_IN_BACKGROUND)

    @After
    fun dropPermission() = instrumentation.uiAutomation.dropShellPermissionIdentity()

    private fun picture(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
    }

    @Test
    fun receivedImagesAreReadableThroughTheProvider() {
        val before = clipboard.changeCount()
        val png = picture(Bitmap.CompressFormat.PNG)
        clipboard.write(assertNotNull(ClipboardContent.ofImage(png)))
        assertNotEquals(before, clipboard.changeCount())
        val description = assertNotNull(manager.primaryClipDescription)
        assertEquals("image/png", description.getMimeType(0), "粘贴的应用据此知道是图片")
        val uri = assertNotNull(manager.primaryClip).getItemAt(0).uri
        assertEquals("content", uri.scheme)
        val seen = context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
        assertEquals(48 to 32, seen.width to seen.height)
        assertContentEquals(png, assertIs<ClipboardContent.Image>(clipboard.read()).bytes)

        // 下一张换掉上一张的文件，缓存不会越积越多。
        clipboard.write(assertNotNull(ClipboardContent.ofImage(picture(Bitmap.CompressFormat.JPEG))))
        assertEquals("image/jpeg", assertNotNull(manager.primaryClipDescription).getMimeType(0))
        assertEquals(1, File(context.cacheDir, "clipboard").listFiles().orEmpty().size)
    }

    @Test
    fun copiedImagesInOtherFormatsAreConverted() {
        @Suppress("DEPRECATION")
        val webp = picture(Bitmap.CompressFormat.WEBP)
        val file = File(File(context.cacheDir, "clipboard").apply { mkdirs() }, "copied.webp").apply { writeBytes(webp) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.clipboard", file)
        manager.setPrimaryClip(ClipData.newUri(context.contentResolver, "别的应用", uri))
        val image = assertIs<ClipboardContent.Image>(clipboard.read())
        assertEquals(ImageFormat.PNG, image.header.format)
        assertEquals(48 to 32, image.header.width to image.header.height)
        file.delete()
    }

    @Test
    fun textStillWorks() {
        val before = clipboard.changeCount()
        Thread.sleep(5) // 变没变看的是时间戳
        manager.setPrimaryClip(ClipData.newPlainText("别的应用", "文字"))
        assertNotEquals(before, clipboard.changeCount())
        assertEquals(ClipboardContent.Text("文字"), clipboard.read())
        assertEquals("文字", clipboard.readText())
    }

    private companion object {
        /** 系统隐藏的权限，没有常量。 */
        const val READ_IN_BACKGROUND = "android.permission.READ_CLIPBOARD_IN_BACKGROUND"
    }
}
