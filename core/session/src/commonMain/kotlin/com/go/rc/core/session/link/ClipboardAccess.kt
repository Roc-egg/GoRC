package com.go.rc.core.session.link

/**
 * 本机剪贴板，由宿主提供（桌面为 AWT）。可从任意线程调用；读写失败不抛异常。会话里读写都在同一个协程里，不会同时进行。
 */
interface ClipboardAccess {
    /**
     * 能否读取：鸿蒙读剪贴板要受限权限或用户点系统的“粘贴”控件，只能写（docs/03 §9.4）。为 false 时会话只把对方的
     * 内容写进本机、不轮询，首页也不显示“粘贴”按钮（输入框里用系统的粘贴即可）。
     */
    val canRead: Boolean get() = true

    /**
     * 读取时系统会不会打扰用户：手机上每读一次别的应用复制的内容都会提示。为 true 时会话开始不去读已有的内容，
     * 只靠 [changeCount] 认出之后新复制的。
     */
    val readingPrompts: Boolean get() = false

    /** 能否把图片写进本机剪贴板；会话据此在 `caps` 里声明 `clipboardImages`。 */
    val acceptsImages: Boolean get() = false

    /** 能否读写剪贴板里的文件（ADR-044）；只有桌面能。 */
    val acceptsFiles: Boolean get() = false

    /** 当前剪贴板里的文本；没有文本或暂时读不到（如被别的程序占用）时为 null。 */
    fun readText(): String?

    /** 写入文本；失败时静默（不影响会话，本机下次复制仍会同步）。 */
    fun writeText(text: String)

    /**
     * 剪贴板变过多少次：会话先看它，变了才 [read]。系统说不出来时为 null，这时每次都读文本来比较，[read] 不应返回图片
     * ——图片要解码，不能每半秒来一次。
     */
    fun changeCount(): Long? = null

    /**
     * 当前的内容；没有能同步的或暂时读不到时为 null。同时有文字与图片时给文字：Excel 复制单元格会附带一张截图。
     * 复制文件时系统会附带文件名与图标，所以有文件就给文件。
     */
    fun read(): ClipboardContent? = readText()?.let(ClipboardContent::Text)

    /** 返回有没有写成；多半是暂时被别的程序占用，会话稍后再试。 */
    fun write(content: ClipboardContent): Boolean {
        if (content is ClipboardContent.Text) writeText(content.text)
        return content is ClipboardContent.Text
    }
}

/** 剪贴板里 GoRC 认得的内容。不实现 toString，避免内容进日志。 */
sealed interface ClipboardContent {
    class Text(
        val text: String,
    ) : ClipboardContent {
        override fun equals(other: Any?) = other is Text && other.text == text

        override fun hashCode() = text.hashCode()
    }

    /** PNG 或 JPEG 文件的原始字节，用 [ofImage] 创建。 */
    class Image private constructor(
        val bytes: ByteArray,
        val header: ImageHeader,
    ) : ClipboardContent {
        override fun equals(other: Any?) = other is Image && other.bytes.contentEquals(bytes)

        override fun hashCode() = bytes.contentHashCode()

        companion object {
            internal fun of(bytes: ByteArray): Image? {
                if (bytes.size > MAX_IMAGE_BYTES) return null
                val header = ImageHeader.of(bytes) ?: return null
                return if (header.width.toLong() * header.height > MAX_PIXELS) null else Image(bytes, header)
            }
        }
    }

    /** 复制的文件与文件夹，本机的完整路径。 */
    class Files(
        val paths: List<String>,
    ) : ClipboardContent {
        override fun equals(other: Any?) = other is Files && other.paths == paths

        override fun hashCode() = paths.hashCode()
    }

    companion object {
        /** 图片上限：与 `gorc-aux` 单个对象的上限相同。 */
        const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

        /** 像素上限：8K 屏幕约 3300 万。很小的文件也能解出极大的图，读之前先挡住。 */
        const val MAX_PIXELS = 100_000_000L

        /** 不是 PNG、JPEG，读不出宽高，或超过上限时为 null。 */
        fun ofImage(bytes: ByteArray): Image? = Image.of(bytes)
    }
}

enum class ImageFormat { PNG, JPEG }

/** 图片文件头里的格式与宽高，不解码。 */
class ImageHeader(
    val format: ImageFormat,
    val width: Int,
    val height: Int,
) {
    companion object {
        private val PNG_START = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52)

        fun of(bytes: ByteArray): ImageHeader? = (png(bytes) ?: jpeg(bytes))?.takeIf { it.width > 0 && it.height > 0 }

        /** 签名之后第一块必须是 IHDR，开头就是宽高。 */
        private fun png(bytes: ByteArray): ImageHeader? {
            if (bytes.size < PNG_START.size + 8 || PNG_START.indices.any { bytes[it] != PNG_START[it] }) return null
            val width = (bytes.u16(16) shl 16) or bytes.u16(18)
            val height = (bytes.u16(20) shl 16) or bytes.u16(22)
            return ImageHeader(ImageFormat.PNG, width, height)
        }

        /** 逐段跳到 SOF（帧头），里面有宽高；在它之前就遇到图像数据或结尾，说明文件不对。 */
        private fun jpeg(bytes: ByteArray): ImageHeader? {
            if (bytes.size < 4 || bytes.u16(0) != 0xFFD8) return null
            var at = 2
            while (at + 9 <= bytes.size) {
                if (bytes.u8(at) != 0xFF) return null
                val marker = bytes.u8(at + 1)
                when {
                    marker == 0xFF -> {
                        at += 1
                    }

                    // 0xC4、0xC8、0xCC 在同一段编号里，但不是帧头。
                    marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC -> {
                        return ImageHeader(ImageFormat.JPEG, width = bytes.u16(at + 7), height = bytes.u16(at + 5))
                    }

                    marker == 0xDA || marker == 0xD9 -> {
                        return null
                    }

                    else -> {
                        val length = bytes.u16(at + 2)
                        if (length < 2) return null
                        at += 2 + length
                    }
                }
            }
            return null
        }

        private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

        private fun ByteArray.u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
    }
}
