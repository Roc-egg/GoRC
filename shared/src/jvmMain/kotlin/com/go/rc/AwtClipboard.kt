package com.go.rc

import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.loadRtc
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.session.link.ImageFormat
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.SystemFlavorMap
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

/**
 * 桌面（Windows / macOS / Linux）系统剪贴板的读写，供会话同步剪贴板（docs/03 §9.4、ADR-043）。
 *
 * AWT 的剪贴板可以在后台线程访问；Windows 上别的程序正占用剪贴板时读写会抛 IllegalStateException，
 * 这里按“暂时读不到”处理（返回 null 或放弃这次写入），会话层下一轮轮询再试。内容不写日志（docs/05 §6），
 * 也不写进临时文件：ImageIO 默认会用磁盘缓存，这里都换成内存的。
 *
 * [changes] 为系统剪贴板变过多少次；说不出来时只同步文本。
 * [setFiles] 为系统另外的办法把文件放进剪贴板（macOS，见 ADR-044）；为 null 时用 AWT。
 */
class AwtClipboard internal constructor(
    private val system: () -> Clipboard,
    private val changes: () -> Long?,
    private val setFiles: ((List<String>) -> Boolean)? = null,
) : ClipboardAccess {
    constructor() : this(
        { Toolkit.getDefaultToolkit().systemClipboard },
        { engine?.clipboardChangeCount() },
        if (isMac) { paths -> engine?.setClipboardFiles(paths) == true } else null,
    )

    // 无头环境（测试、服务器）取系统剪贴板会抛 HeadlessException：此时不同步。
    private val clipboard: Clipboard? by lazy {
        try {
            system()
        } catch (_: Exception) {
            null
        }
    }

    /** 引擎给临时内容加的标记（paste_text.cpp）；要先登记，AWT 才会把这个系统类型报上来。 */
    private val typedFlavor by lazy {
        DataFlavor("$TYPED_TYPE;class=java.io.InputStream").also {
            (SystemFlavorMap.getDefaultFlavorMap() as? SystemFlavorMap)?.addFlavorForUnencodedNative(TYPED_TYPE, it)
        }
    }

    override val acceptsImages: Boolean get() = clipboard != null

    override val acceptsFiles: Boolean get() = clipboard != null

    override fun changeCount(): Long? = changes()

    override fun readText(): String? = reading(::text)

    override fun read(): ClipboardContent? =
        reading { system ->
            // 复制文件时系统会附带文件名与图标，所以先看文件。
            files(system)?.let { return@reading it }
            val text = text(system)
            // 有的程序复制图片时附带一段空白文字。
            if (text.isNullOrBlank()) image(system) ?: text?.let(ClipboardContent::Text) else ClipboardContent.Text(text)
        }

    override fun writeText(text: String) {
        put(StringSelection(text))
    }

    override fun write(content: ClipboardContent): Boolean =
        when (content) {
            is ClipboardContent.Text -> {
                put(StringSelection(content.text))
            }

            is ClipboardContent.Image -> {
                // 解不开的不写：只放原始字节，多数程序粘贴不出来，还把用户原来的内容冲掉了。
                val decoded = decode(content.bytes)
                decoded == null || put(Offer(formats(content, decoded)))
            }

            is ClipboardContent.Files -> {
                setFiles?.invoke(content.paths) ?: put(Offer(formats(content.paths.map(::File))))
            }
        }

    /** Linux 上引擎借剪贴板输入文字（ADR-036）：那是对方刚打的字，不是本机复制的内容，不能再发回去。 */
    private fun <T> reading(block: (Clipboard) -> T?): T? {
        val system = clipboard ?: return null
        return try {
            if (system.isDataFlavorAvailable(typedFlavor)) return null
            // 读完再看一次：可能恰好在读之前换上。
            block(system).takeUnless { system.isDataFlavorAvailable(typedFlavor) }
        } catch (_: Exception) {
            // IllegalStateException（被占用）、UnsupportedFlavorException（读的瞬间内容变了）、IOException
            null
        }
    }

    private fun text(system: Clipboard): String? =
        if (system.isDataFlavorAvailable(DataFlavor.stringFlavor)) system.getData(DataFlavor.stringFlavor) as? String else null

    private fun image(system: Clipboard): ClipboardContent.Image? {
        if (changes() == null) return null
        // 截图工具与浏览器放进来的多半就是 PNG：直接用，不必解码再编码。别的 Java 程序在 macOS 上会把 TIFF 标成 PNG，内容不对就往下走。
        for (raw in listOf(PNG, JPEG)) {
            if (!system.isDataFlavorAvailable(raw)) continue
            val bytes = (system.getData(raw) as? InputStream)?.use { it.readNBytes(ClipboardContent.MAX_IMAGE_BYTES + 1) }
            bytes?.let(ClipboardContent::ofImage)?.let { return it }
        }
        if (!system.isDataFlavorAvailable(DataFlavor.imageFlavor)) return null
        return (system.getData(DataFlavor.imageFlavor) as? Image)?.let(::encode)
    }

    private fun files(system: Clipboard): ClipboardContent.Files? {
        if (!system.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) return null
        val files = (system.getData(DataFlavor.javaFileListFlavor) as? List<*>)?.mapNotNull { (it as? File)?.path }
        return files?.takeIf { it.isNotEmpty() }?.let(ClipboardContent::Files)
    }

    /** 被别的程序占用时返回 false。 */
    private fun put(content: Transferable): Boolean =
        try {
            clipboard?.setContents(content, null)
            clipboard != null
        } catch (_: Exception) {
            false
        }

    /** 剪贴板上的几种格式，粘贴的程序要哪种才现做哪种。 */
    private class Offer(
        private val formats: Map<DataFlavor, () -> Any>,
    ) : Transferable {
        override fun getTransferDataFlavors() = formats.keys.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in formats

        override fun getTransferData(flavor: DataFlavor): Any = (formats[flavor] ?: throw UnsupportedFlavorException(flavor))()
    }

    private companion object {
        const val TYPED_TYPE = "application/x-gorc-typed"
        const val JPEG_QUALITY = 0.92f

        /** 图片文件的原始字节。 */
        val PNG = rawImage("image/png", "PNG")
        val JPEG = rawImage("image/jpeg", "JFIF")

        /**
         * AWT 默认只把系统的图片格式对应到解码后的图，原始字节要自己登记，否则读不到系统里现成的 PNG，写出去的别的程序也不认。
         * 系统里的名字：macOS、Windows 为 [native]，X11 就是 MIME 类型。
         */
        fun rawImage(
            mime: String,
            native: String,
        ): DataFlavor {
            val flavor = DataFlavor("$mime;class=java.io.InputStream")
            val map = SystemFlavorMap.getDefaultFlavorMap() as? SystemFlavorMap ?: return flavor
            map.getNativesForFlavor(DataFlavor.imageFlavor).filter { it == native || it == mime }.forEach {
                map.addFlavorForUnencodedNative(it, flavor)
                map.addUnencodedNativeForFlavor(flavor, it)
            }
            return flavor
        }

        val engine by lazy { runCatching { Engines.loadRtc() }.getOrNull() }

        fun decode(bytes: ByteArray): BufferedImage? =
            runCatching {
                ImageIO.read(MemoryCacheImageInputStream(ByteArrayInputStream(bytes)))
            }.getOrNull()

        /**
         * 原始字节让认得它的程序拿到与对方复制的一模一样的图，其余的用系统的位图格式。macOS 上只放 PNG（与系统截图一样）：
         * AWT 在那里把解码后的图一律编成 TIFF，却也标成 PNG 与 JPEG，会让只认标签的程序粘贴失败。
         */
        fun formats(
            content: ClipboardContent.Image,
            decoded: BufferedImage,
        ): Map<DataFlavor, () -> Any> {
            val isPng = content.header.format == ImageFormat.PNG
            return buildMap {
                put(if (isPng) PNG else JPEG) { ByteArrayInputStream(content.bytes) }
                when {
                    !isMac -> put(DataFlavor.imageFlavor) { decoded }
                    !isPng -> put(PNG) { ByteArrayInputStream(encode(decoded, "png")) }
                }
            }
        }

        /** Linux 上 GNOME 的文件管理器只认自己的格式；KDE 等认 AWT 给的 text/uri-list。 */
        fun formats(files: List<File>): Map<DataFlavor, () -> Any> =
            buildMap {
                put(DataFlavor.javaFileListFlavor) { files }
                if (!isLinux) return@buildMap
                put(GNOME_FILES) {
                    val lines =
                        listOf("copy") +
                            files.map {
                                it
                                    .toPath()
                                    .toUri()
                                    .toASCIIString()
                                    .removeSuffix("/")
                            }
                    ByteArrayInputStream(lines.joinToString("\n").toByteArray())
                }
            }

        val GNOME_FILES by lazy {
            val native = "x-special/gnome-copied-files"
            DataFlavor("$native;class=java.io.InputStream").also {
                (SystemFlavorMap.getDefaultFlavorMap() as? SystemFlavorMap)?.addUnencodedNativeForFlavor(it, native)
            }
        }

        val isMac = System.getProperty("os.name").startsWith("Mac")
        val isLinux = System.getProperty("os.name").startsWith("Linux")

        /** 先用 PNG；超过上限（多半是照片）再用 JPEG，还超过就不同步。 */
        fun encode(image: Image): ClipboardContent.Image? {
            val largest = (image as? MultiResolutionImage)?.resolutionVariants?.maxByOrNull { it.getWidth(null) } ?: image
            val source = largest as? BufferedImage ?: draw(largest, BufferedImage.TYPE_INT_ARGB) ?: return null
            return ClipboardContent.ofImage(encode(source, "png"))
                ?: draw(source, BufferedImage.TYPE_INT_RGB)?.let { ClipboardContent.ofImage(encode(it, "jpeg")) }
        }

        fun encode(
            image: BufferedImage,
            format: String,
        ): ByteArray {
            val bytes = ByteArrayOutputStream()
            val writer = ImageIO.getImageWritersByFormatName(format).next()
            try {
                MemoryCacheImageOutputStream(bytes).use { output ->
                    writer.output = output
                    val options = writer.defaultWriteParam
                    if (format == "jpeg") {
                        options.compressionMode = ImageWriteParam.MODE_EXPLICIT
                        options.compressionQuality = JPEG_QUALITY
                    }
                    writer.write(null, IIOImage(image, null, null), options)
                }
            } finally {
                writer.dispose()
            }
            return bytes.toByteArray()
        }

        fun draw(
            image: Image,
            type: Int,
        ): BufferedImage? {
            val width = image.getWidth(null)
            val height = image.getHeight(null)
            if (width <= 0 || height <= 0) return null
            return BufferedImage(width, height, type).also { target ->
                val graphics = target.createGraphics()
                // JPEG 没有透明：透明处画成白色，不是黑色。
                if (type == BufferedImage.TYPE_INT_RGB) {
                    graphics.color = java.awt.Color.WHITE
                    graphics.fillRect(0, 0, width, height)
                }
                graphics.drawImage(image, 0, 0, null)
                graphics.dispose()
            }
        }
    }
}
