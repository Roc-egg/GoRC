@file:OptIn(ExperimentalForeignApi::class)

package com.go.rc

import androidx.compose.ui.napi.JsFunction
import androidx.compose.ui.napi.jsFunction
import androidx.compose.ui.napi.nApiValue
import com.go.rc.files.SandboxFiles
import com.go.rc.files.SandboxSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.linux.statfs
import platform.posix.AT_FDCWD
import platform.posix.stat
import platform.posix.timespec
import platform.posix.utimensat
import kotlin.coroutines.resume

/**
 * 鸿蒙的文件能力（ADR-041）：应用只能读写“下载”里属于自己的文件夹，用户在系统窗口里允许一次；别处的文件经系统的选择器
 * 复制进来。系统窗口只有 ArkTS 接口，经 [OhosPlatformBridge] 调用。
 */
internal class OhosFilesHost(
    private val bridge: OhosPlatformBridge,
    /** 选择器先复制到这里，再移进目标文件夹。 */
    cacheDirectory: String,
) : FilesHost {
    private val folder = MutableStateFlow(bridge.downloadFolder())
    private val mutableGranted = MutableStateFlow(folder.value != null)
    override val granted: StateFlow<Boolean> = mutableGranted.asStateFlow()
    override val store = SandboxFiles(Dispatchers.IO, "Go远程", OhosSystem) { folder.value }
    private val picked = Path(cacheDirectory, "picked")

    /** 回调交给 ArkTS 的是 napi 函数，用完再释放。 */
    private var callback: JsFunction<*, *>? = null

    override fun requestAccess() =
        bridge.post {
            // ArkTS 那边回调时不带参数：这里多写一个，取参数时会越界，整个应用退出。
            val done =
                jsFunction<Any, Unit> {
                    folder.value = downloadFolder()
                    mutableGranted.value = folder.value != null
                }
            callback?.dispose()
            callback = done
            call("requestDownloadFolder", done.jsValue)
        }

    override val importer =
        FileImporter { target ->
            withContext(Dispatchers.IO) {
                SystemFileSystem.createDirectories(picked)
                SystemFileSystem.list(picked).forEach { SystemFileSystem.delete(it) }
            }
            val count =
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { continuation ->
                        val done = jsFunction<Any, String, Unit> { if (continuation.isActive) continuation.resume(it?.toIntOrNull() ?: 0) }
                        callback?.dispose()
                        callback = done
                        bridge.call("pickFiles", picked.toString().nApiValue(), done.jsValue)
                    }
                }
            if (count > 0) for (file in SystemFileSystem.list(picked)) store.adopt(file.toString(), target)
            count > 0
        }
}

private object OhosSystem : SandboxSystem {
    override fun modifiedMillis(path: String): Long? =
        memScoped {
            val info = alloc<stat>()
            if (stat(path, info.ptr) != 0) null else info.st_mtim.tv_sec * 1000 + info.st_mtim.tv_nsec / 1_000_000
        }

    override fun setModifiedMillis(
        path: String,
        millis: Long,
    ) {
        memScoped {
            // 访问时间与修改时间。
            val times = allocArray<timespec>(2)
            for (index in 0..1) {
                times[index].tv_sec = millis / 1000
                times[index].tv_nsec = millis % 1000 * 1_000_000
            }
            utimensat(AT_FDCWD, path, times, 0)
        }
    }

    override fun freeBytes(path: String): Long? =
        memScoped {
            val info = alloc<statfs>()
            if (statfs(path, info.ptr) != 0) null else info.f_bavail.toLong() * info.f_bsize.toLong()
        }
}
