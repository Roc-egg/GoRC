package com.go.rc

import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import java.awt.Color
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 桌面剪贴板的图片读写（ADR-043）。用 AWT 的内存剪贴板，不动正在用的系统剪贴板；真实的系统剪贴板只在提交检查的机器上试。 */
class AwtClipboardTest {
    private val memory = Clipboard("test")
    private var count: Long? = 1
    private val clipboard = AwtClipboard({ memory }, { count })

    private fun picture(
        width: Int = 40,
        height: Int = 30,
        type: Int = BufferedImage.TYPE_INT_ARGB,
    ) = BufferedImage(width, height, type).apply {
        for (x in 0 until width) for (y in 0 until height) setRGB(x, y, Color(x * 6 % 256, y * 8 % 256, 90).rgb)
    }

    private fun file(
        image: BufferedImage,
        format: String,
    ) = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun copy(vararg contents: Pair<DataFlavor, () -> Any>) {
        val offered = contents.toMap()
        memory.setContents(
            object : Transferable {
                override fun getTransferDataFlavors() = offered.keys.toTypedArray()

                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in offered

                override fun getTransferData(flavor: DataFlavor) = offered.getValue(flavor)()
            },
            null,
        )
    }

    @Test
    fun usesTheOriginalPngWhenTheSystemHasOne() {
        val png = file(picture(), "png")
        copy(PNG to { ByteArrayInputStream(png) }, DataFlavor.imageFlavor to { error("有 PNG 就不该再解码") })
        assertContentEquals(png, assertIs<ClipboardContent.Image>(clipboard.read()).bytes)
    }

    @Test
    fun encodesOtherImagesAsPng() {
        val source = picture()
        copy(DataFlavor.imageFlavor to { source })
        val image = assertIs<ClipboardContent.Image>(clipboard.read())
        assertEquals(ImageFormat.PNG, image.header.format)
        assertEquals(40 to 30, image.header.width to image.header.height)
        val decoded = ImageIO.read(ByteArrayInputStream(image.bytes))
        assertEquals(source.getRGB(17, 21), decoded.getRGB(17, 21))
    }

    /** 压不小的图（噪点像照片一样）：PNG 超过上限，改用 JPEG。 */
    @Test
    fun fallsBackToJpegWhenPngIsTooLarge() {
        val random = Random(7)
        val noise = BufferedImage(2600, 2400, BufferedImage.TYPE_INT_RGB)
        val row = IntArray(noise.width)
        for (y in 0 until noise.height) {
            for (x in row.indices) row[x] = random.nextInt(0x1000000)
            noise.setRGB(0, y, row.size, 1, row, 0, row.size)
        }
        copy(DataFlavor.imageFlavor to { noise })
        val image = assertIs<ClipboardContent.Image>(clipboard.read())
        assertEquals(ImageFormat.JPEG, image.header.format)
        assertEquals(2600 to 2400, image.header.width to image.header.height)
    }

    @Test
    fun textWinsOverTheImageThatComesWithIt() {
        copy(DataFlavor.stringFlavor to { "A1\tB1" }, DataFlavor.imageFlavor to { picture() })
        assertEquals(ClipboardContent.Text("A1\tB1"), clipboard.read())
        copy(DataFlavor.stringFlavor to { " \n" }, DataFlavor.imageFlavor to { picture() })
        assertIs<ClipboardContent.Image>(clipboard.read())
    }

    @Test
    fun filesWinAndUncountableClipboardsGiveNoImage() {
        copy(DataFlavor.javaFileListFlavor to { listOf(File("a.png")) }, DataFlavor.imageFlavor to { picture() })
        assertEquals(ClipboardContent.Files(listOf("a.png")), clipboard.read(), "复制的是文件，附带的是图标")
        // 系统说不出剪贴板变过没有：每半秒都会来读，不能每次都解码图片。
        count = null
        copy(DataFlavor.imageFlavor to { picture() })
        assertNull(clipboard.read())
        memory.setContents(StringSelection("文字照常"), null)
        assertEquals(ClipboardContent.Text("文字照常"), clipboard.read())
    }

    @Test
    fun writtenImagesReadBackUnchanged() {
        for (format in listOf("png", "jpeg")) {
            val bytes = file(picture(type = BufferedImage.TYPE_INT_RGB), format)
            clipboard.write(assertNotNull(ClipboardContent.ofImage(bytes)))
            val back = assertIs<ClipboardContent.Image>(clipboard.read())
            assertEquals(40 to 30, back.header.width to back.header.height)
            if (format == "png") assertContentEquals(bytes, back.bytes)
        }
    }

    @Test
    fun brokenImagesDoNotReplaceTheClipboard() {
        memory.setContents(StringSelection("原来的"), null)
        val broken = file(picture(), "png").copyOf(60) // 文件头完好，像素没了
        clipboard.write(assertNotNull(ClipboardContent.ofImage(broken)))
        assertEquals("原来的", clipboard.readText())
    }

    /**
     * 真实的系统剪贴板：各系统把 PNG 映射成什么名字、写进去的别的程序认不认，只有这样试得出来。会冲掉剪贴板里的内容，
     * 所以只在设了 GORC_TEST_CLIPBOARD=1 的机器（提交检查）上跑。
     */
    @Test
    fun realSystemClipboardKeepsImages() {
        if (System.getenv("GORC_TEST_CLIPBOARD") != "1") return
        val real = AwtClipboard()
        val before = assertNotNull(real.changeCount(), "引擎说得出剪贴板变过多少次")
        assertEquals(before, real.changeCount(), "没有人动就不变")

        val png = assertNotNull(ClipboardContent.ofImage(file(picture(320, 200), "png")))
        real.write(png)
        Thread.sleep(300) // X11 的通知要等一下才到
        val written = real.changeCount()
        assertNotEquals(before, written, "写了就变")
        assertEquals(listOf("image=320x200"), ClipboardProbe.read(), "别的程序拿得到")
        assertContentEquals(png.bytes, assertIs<ClipboardContent.Image>(real.read()).bytes, "读回来的就是写进去的，不会弹回给对方")

        // 别的程序只放位图（没有现成的 PNG）时，自己编码。
        ClipboardProbe.withCopiedBitmap {
            Thread.sleep(300)
            assertNotEquals(written, real.changeCount(), "别的程序写了也算变")
            val copied = assertIs<ClipboardContent.Image>(real.read())
            assertEquals(120 to 80, copied.header.width to copied.header.height)
            assertEquals(0x3366CC, ImageIO.read(ByteArrayInputStream(copied.bytes)).getRGB(11, 13) and 0xFFFFFF)
        }

        // 文件（ADR-044）：名字里有空格、井号与中文，别的程序拿到的路径不能走样。
        val folder = Files.createTempDirectory("gorc files").toRealPath()
        val files = listOf("会议 记录 #1.txt", "子文件夹").map { folder.resolve(it) }
        files[0].writeText("内容")
        files[1].createDirectory()
        assertTrue(real.write(ClipboardContent.Files(files.map { it.toString() })))
        assertEquals(files.map { "file=$it" }, ClipboardProbe.read().filter { it.startsWith("file=") })
        assertEquals(files.map { "$it" }, assertIs<ClipboardContent.Files>(real.read()).paths)
        folder.toFile().deleteRecursively()

        real.writeText("GoRC 剪贴板")
        assertEquals(listOf("text=GoRC 剪贴板"), ClipboardProbe.read())
        assertEquals(ClipboardContent.Text("GoRC 剪贴板"), real.read())
    }

    private companion object {
        val PNG = DataFlavor("image/png;class=java.io.InputStream")
    }
}
