package com.go.rc.ui.files

import androidx.compose.ui.graphics.Color
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.ic_app
import gorc.shared.generated.resources.ic_archive
import gorc.shared.generated.resources.ic_file
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_image
import gorc.shared.generated.resources.ic_music
import gorc.shared.generated.resources.ic_video
import org.jetbrains.compose.resources.DrawableResource

/** `684 KB`、`1.2 GB`：小于 100 时留一位小数。按 1024 进位，与 Windows 一致。 */
internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var unit = 0
    var scaled = bytes * 10 / 1024 // 十分之一个单位
    while (scaled >= 1000 * 10 && unit < UNITS.lastIndex) {
        scaled /= 1024
        unit += 1
    }
    val text = if (scaled >= 1000 || scaled % 10 == 0L) "${scaled / 10}" else "${scaled / 10}.${scaled % 10}"
    return "$text ${UNITS[unit]}"
}

private val UNITS = listOf("KB", "MB", "GB", "TB")

/** 文件夹路径的最后一级；根目录就是它自己。不知道对方用哪种分隔符，两种都认。 */
internal fun folderName(path: String): String =
    path
        .trimEnd('/', '\\')
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .ifEmpty { path }

/** 对方给的名字里可能夹着看不见的方向控制符，让 `…gpj.exe` 显示得像图片；显示时去掉。 */
internal fun visibleName(name: String): String =
    name.filterNot {
        it in '\u200B'..'\u200F' || it in '\u202A'..'\u202E' || it in '\u2060'..'\u2069' || it == '\uFEFF' || it.isISOControl()
    }

/** 按扩展名分的几类，只决定图标与颜色。 */
internal enum class FileKind(
    val icon: DrawableResource,
    /** 浅色界面上图标的颜色；底色由它调淡，深色界面上再提亮。 */
    val color: Color,
    vararg val extensions: String,
) {
    FOLDER(Res.drawable.ic_folder, Color(0xFF3054F2)),
    IMAGE(
        Res.drawable.ic_image,
        Color(0xFFB83F94),
        "jpg",
        "jpeg",
        "png",
        "gif",
        "webp",
        "heic",
        "heif",
        "bmp",
        "svg",
        "tif",
        "tiff",
        "psd",
        "ico",
    ),
    VIDEO(Res.drawable.ic_video, Color(0xFF7650EE), "mp4", "mov", "mkv", "avi", "webm", "m4v", "wmv", "flv", "ts", "rmvb"),
    MUSIC(Res.drawable.ic_music, Color(0xFFC2456B), "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "wma", "ape"),
    ARCHIVE(Res.drawable.ic_archive, Color(0xFFA05A00), "zip", "rar", "7z", "tar", "gz", "tgz", "xz", "bz2", "zst", "iso"),
    APP(Res.drawable.ic_app, Color(0xFF5B667F), "exe", "msi", "dmg", "pkg", "apk", "hap", "ipa", "deb", "rpm", "appimage", "bat", "sh"),
    DOCUMENT(Res.drawable.ic_file, Color(0xFF0A7A90)),
    ;

    companion object {
        fun of(
            name: String,
            folder: Boolean,
        ): FileKind {
            if (folder) return FOLDER
            val extension = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { extension in it.extensions } ?: DOCUMENT
        }
    }
}
