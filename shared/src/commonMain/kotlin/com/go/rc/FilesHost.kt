package com.go.rc

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.go.rc.core.session.link.FileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 宿主提供的文件能力（ADR-041）：主控端看本机一栏、收发文件用它，被控端也用它应答对方。 */
interface FilesHost {
    val store: FileStore

    /** 系统允许读写本机的文件。Android 要用户去系统设置里打开，鸿蒙要在系统窗口里答应；其他平台不用问，总是 true。 */
    val granted: StateFlow<Boolean> get() = Granted

    /** 请用户允许，结果经 [granted] 得知。 */
    fun requestAccess() = Unit

    /** 有人想看系统相册，而系统还没有允许（只有 iOS）：界面据此显示“去允许”。 */
    val photosBlocked: StateFlow<Boolean> get() = NotBlocked

    /** 请用户允许访问相册；拒绝过的只能去系统设置里打开。 */
    fun requestPhotos() = Unit

    /** 应用只能读写自己文件夹的平台（iOS、鸿蒙）：经系统的文件选择器把别处的文件加进来。其他平台为 null。 */
    val importer: FileImporter? get() = null

    /** 在系统的文件管理器里显示这个文件；做不到的平台为 null，不显示按钮。 */
    val reveal: ((path: String) -> Unit)? get() = null

    /** 独立的文件窗口；没有多窗口的平台为 null，改成一整页。 */
    val window: FilesWindow? get() = null

    private companion object {
        val Granted: StateFlow<Boolean> = MutableStateFlow(true)
        val NotBlocked: StateFlow<Boolean> = MutableStateFlow(false)
    }
}

fun interface FileImporter {
    /** 让用户选文件，复制进 [folder]；什么也没选时返回 false。 */
    suspend fun importInto(folder: String): Boolean
}

/** 桌面的文件传输窗口。 */
interface FilesWindow {
    /** 左上角被系统窗口按钮占用的宽度（dp），界面铺到标题栏下面时才有；为 0 时标题写在系统标题栏上。 */
    val controlsWidth: Int

    /** [requests] 每次变化都把窗口叫到最前面：它可能被主窗口盖住了，也可能最小化了。 */
    @Composable
    fun Show(
        title: String,
        requests: Int,
        onClose: () -> Unit,
        content: @Composable () -> Unit,
    )

    /** 接住从系统文件管理器拖进来的文件：[onHover] 告知是不是正拖在上面，[onDrop] 按所在的文件夹各调用一次。 */
    @Composable
    fun dropTarget(
        onHover: (Boolean) -> Unit,
        onDrop: (folder: String, names: List<String>) -> Unit,
    ): Modifier
}
