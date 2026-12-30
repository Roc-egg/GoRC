package com.go.rc.files

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileStoreException
import java.awt.Desktop
import java.io.File
import java.nio.file.Path

/**
 * 移到系统的废纸篓（回收站）；做不到的系统返回 null。移不进去时报告失败，不改成直接删掉：确认窗口已经告诉用户能找回来。
 */
internal fun desktopTrash(platform: DevicePlatform): ((Path) -> Unit)? =
    when {
        // Java 在 Linux 上没有这个能力；GNOME 自带的 gio 按 freedesktop 的规范放进废纸篓。
        platform == DevicePlatform.LINUX -> findGio()?.let { gio -> { item -> trashWithGio(gio, item) } }

        Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) -> ::trashWithDesktop

        else -> null
    }

private fun trashWithDesktop(item: Path) {
    if (!Desktop.getDesktop().moveToTrash(item.toFile())) throw FileStoreException(FileProblem.WRITE_FAILED)
}

private fun trashWithGio(
    gio: String,
    item: Path,
) {
    val process = ProcessBuilder(gio, "trash", "--", item.toString()).redirectErrorStream(true).start()
    process.inputStream.use { it.readBytes() }
    if (process.waitFor() != 0) throw FileStoreException(FileProblem.WRITE_FAILED)
}

private fun findGio(): String? =
    System
        .getenv("PATH")
        .orEmpty()
        .split(File.pathSeparator)
        .map { File(it, "gio") }
        .firstOrNull { it.canExecute() }
        ?.path
