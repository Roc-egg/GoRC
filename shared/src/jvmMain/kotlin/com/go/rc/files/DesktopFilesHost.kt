package com.go.rc.files

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import com.go.rc.FilesHost
import com.go.rc.FilesWindow
import com.go.rc.core.log.Log
import com.go.rc.core.model.DevicePlatform
import java.awt.Desktop
import java.io.File
import java.net.URI

/** 桌面的文件能力（ADR-041）：直接读写磁盘，“打开所在文件夹”交给系统的文件管理器。窗口见 [com.go.rc.background.DesktopWindows]。 */
class DesktopFilesHost(
    private val platform: DevicePlatform,
    /** 界面铺到标题栏下面时，左上角三个按钮的宽度（dp）；为 0 时用系统标题栏。 */
    controlsWidth: Int,
    clipboard: ClipboardStaging? = null,
) : FilesHost {
    override val store = desktopFiles(platform, clipboard)
    override val window: FilesWindow = DesktopFilesWindow(controlsWidth)

    override val reveal: (String) -> Unit = { path ->
        // 交给另一个线程：系统的文件管理器没有启动时要等一会儿。
        Thread({ revealFile(File(path)) }, "reveal-file").start()
    }

    private fun revealFile(file: File) {
        runCatching {
            when {
                // 选中这个文件，不只是打开文件夹。explorer 的参数要连成一个，成功时也不返回 0。
                platform == DevicePlatform.WINDOWS && file.exists() -> ProcessBuilder("explorer.exe", "/select,${file.path}").start()

                platform == DevicePlatform.MACOS && file.exists() -> ProcessBuilder("open", "-R", file.path).start()

                else -> Desktop.getDesktop().open(file.parentFile)
            }
        }.onFailure { Log.w("file") { "打不开文件管理器：${it::class.simpleName}" } }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private class DesktopFilesWindow(
    override val controlsWidth: Int,
) : FilesWindow {
    @Composable
    override fun dropTarget(
        onHover: (Boolean) -> Unit,
        onDrop: (folder: String, names: List<String>) -> Unit,
    ): Modifier {
        val hover by rememberUpdatedState(onHover)
        val drop by rememberUpdatedState(onDrop)
        val target =
            remember {
                object : DragAndDropTarget {
                    override fun onEntered(event: DragAndDropEvent) = hover(true)

                    override fun onExited(event: DragAndDropEvent) = hover(false)

                    override fun onEnded(event: DragAndDropEvent) = hover(false)

                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        hover(false)
                        val data = event.dragData() as? DragData.FilesList ?: return false
                        val files = data.readFiles().mapNotNull { uri -> runCatching { File(URI(uri)) }.getOrNull() }.filter { it.exists() }
                        for ((folder, items) in files.filter { it.parent != null }.groupBy { it.parent }) {
                            drop(
                                folder,
                                items.map { it.name },
                            )
                        }
                        return files.isNotEmpty()
                    }
                }
            }
        return Modifier.dragAndDropTarget({ it.dragData() is DragData.FilesList }, target)
    }
}
