package com.go.rc.core.protocol.file

/**
 * 把对方给的路径变成可以放心在本机建文件的名字（docs/03 §9.5）。
 *
 * 名字来自对方：可能带 `..` 跳出目录、用系统不允许的字符或 Windows 的保留设备名，也可能夹着方向控制符，
 * 让 `…gpj.exe` 看着像图片。在任何平台上都按最严的规则（Windows）来，存到移动硬盘或再传给别的电脑也不会出错。
 */
object SafePath {
    /** 每一级的 UTF-8 字节上限：多数文件系统是 255，留出重名时加编号的余地。 */
    const val MAX_NAME_BYTES = 200

    private const val MAX_EXTENSION_CHARS = 20
    private const val FALLBACK_NAME = "file"
    private const val FORBIDDEN = "<>:\"|?*"
    private val RESERVED =
        setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

    /** 清洗后的各级名字，至少一级；空的与 `.` 去掉，`..` 当成普通名字。 */
    fun segments(path: String): List<String> =
        path
            .split('/', '\\')
            .filter { it.isNotBlank() && it.trim() != "." }
            .map(::name)
            .ifEmpty { listOf(FALLBACK_NAME) }

    fun name(raw: String): String {
        val cleaned =
            buildString {
                for (char in raw) {
                    when {
                        char.isInvisible() -> {}

                        char.isISOControl() || char in FORBIDDEN || char == '/' || char == '\\' -> {
                            append('_')
                        }

                        else -> {
                            append(char)
                        }
                    }
                }
            }.trim()
                // Windows 会悄悄去掉结尾的点与空格，`..` 也在这里变成空的。
                .trimEnd('.', ' ')
                .ifEmpty { FALLBACK_NAME }
        // `NUL.txt` 在 Windows 上同样指向设备。
        val safe = if (cleaned.substringBefore('.').trim().uppercase() in RESERVED) "_$cleaned" else cleaned
        return shorten(safe)
    }

    /** 重名时的第 [index] 个名字：`报告.pdf` → `报告 (1).pdf`。 */
    fun numbered(
        name: String,
        index: Int,
    ): String {
        val (stem, extension) = split(name)
        return "$stem ($index)$extension"
    }

    private fun shorten(name: String): String {
        if (name.encodeToByteArray().size <= MAX_NAME_BYTES) return name
        val (stem, extension) = split(name)
        val room = MAX_NAME_BYTES - extension.encodeToByteArray().size
        var end = 0
        var bytes = 0
        while (end < stem.length) {
            val width = if (stem[end].isHighSurrogate() && end + 1 < stem.length) 2 else 1
            val size = stem.substring(end, end + width).encodeToByteArray().size
            if (bytes + size > room) break
            bytes += size
            end += width
        }
        return stem.substring(0, end).trimEnd('.', ' ').ifEmpty { FALLBACK_NAME } + extension
    }

    /** 扩展名含点；太长的不当扩展名，开头的点（`.gitignore`）也不算。 */
    private fun split(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || name.length - dot > MAX_EXTENSION_CHARS) return name to ""
        return name.substring(0, dot) to name.substring(dot)
    }

    /** 零宽字符与方向控制符：看不见，却能让名字显示得与实际不同。 */
    private fun Char.isInvisible(): Boolean =
        this in '\u200B'..'\u200F' || this in '\u202A'..'\u202E' || this in '\u2060'..'\u2069' || this == '\uFEFF'
}
