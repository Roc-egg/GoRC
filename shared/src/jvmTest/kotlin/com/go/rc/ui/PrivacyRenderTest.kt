package com.go.rc.ui

import com.go.rc.PrivacyBackground
import com.go.rc.ui.controlled.DesktopPrivacyHost
import com.go.rc.ui.settings.limitTo
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 隐私屏画出来的像素：不透明、尺寸正确、内容对得上设置（ADR-034）。 */
class PrivacyRenderTest {
    private val directory: File = Files.createTempDirectory("gorc-privacy").toFile()

    private fun ByteArray.pixel(
        x: Int,
        y: Int,
    ): List<Int> = ((y * WIDTH + x) * 4).let { at -> (0..3).map { this[at + it].toInt() and 0xFF } }

    @Test
    fun blackBackgroundWithoutTextShowsOnlyTheMark() =
        runTest {
            val pixels = DesktopPrivacyHost(directory.path).render(WIDTH, HEIGHT, PrivacyBackground.BLACK, "")
            assertEquals(WIDTH * HEIGHT * 4, pixels.size)
            assertEquals(listOf(0, 0, 0, 255), pixels.pixel(2, 2))
            assertTrue((0 until WIDTH * HEIGHT).any { pixels[it * 4] == 0xFF.toByte() }, "中间有白色的图标")
        }

    /** 存下来的图片下次启动还在；没有文字时原样显示，有文字时压暗。 */
    @Test
    fun pictureIsShownAsIsUnlessThereIsText() =
        runTest {
            val surface = Surface.makeRasterN32Premul(40, 40).apply { canvas.clear(Color.makeRGB(0, 0, 250)) }
            val picture = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
            File(directory, "privacy-screen.jpg").writeBytes(picture)
            val host = DesktopPrivacyHost(directory.path)
            val plain = host.render(WIDTH, HEIGHT, PrivacyBackground.IMAGE, "").pixel(WIDTH / 2, HEIGHT / 2)
            assertTrue(plain[0] > 240 && plain[2] < 10, "BGRA：$plain")
            val dimmed = host.render(WIDTH, HEIGHT, PrivacyBackground.IMAGE, "字").pixel(5, HEIGHT - 5)
            assertTrue(dimmed[0] in 50..160, "压暗后 $dimmed")
        }

    @Test
    fun longTextIsCutOnCharacterBoundaries() {
        assertEquals("ab", "abc".limitTo(2))
        assertEquals("a", "a😀".limitTo(2))
        assertEquals("a😀", "a😀".limitTo(3))
    }

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 200
    }
}
