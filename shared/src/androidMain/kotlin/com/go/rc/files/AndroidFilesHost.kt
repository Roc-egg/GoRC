package com.go.rc.files

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import com.go.rc.FilesHost
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.PlaceKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Android 的文件能力（ADR-041）：直接读写共享存储（内部存储与存储卡），要用户打开“所有文件访问权限”（Android 11 起，在系统
 * 设置里）或答应读写存储（更早的系统，弹窗经 [ask]）。回到应用时由宿主调用 [refresh]。
 */
class AndroidFilesHost(
    private val activity: Activity,
    private val ask: (Array<String>) -> Unit,
) : FilesHost {
    private val context: Context = activity.applicationContext
    private val mutableGranted = MutableStateFlow(isAllowed())
    override val granted: StateFlow<Boolean> = mutableGranted.asStateFlow()

    override val store =
        DiskFiles(
            DevicePlatform.ANDROID,
            allowed = ::isAllowed,
            // 图片、视频要登记过，相册里才看得到。
            onStored = { MediaScannerConnection.scanFile(context, arrayOf(it.toString()), null, null) },
            findPlaces = ::places,
        )

    fun refresh() {
        mutableGranted.value = isAllowed()
    }

    private fun isAllowed(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    override fun requestAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ask(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
            return
        }
        try {
            val own = Uri.parse("package:${context.packageName}")
            activity.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, own))
        } catch (_: ActivityNotFoundException) {
            // 有的系统没有单个应用的页面，去总的列表里找。
            activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun places(): List<FilePlace> {
        @Suppress("DEPRECATION") // 有了上面的权限，直接按路径读写仍是系统支持的做法。
        val main = Environment.getExternalStorageDirectory()
        val usual =
            listOf(
                PlaceKind.DOWNLOADS to Environment.DIRECTORY_DOWNLOADS,
                PlaceKind.PICTURES to Environment.DIRECTORY_DCIM,
                PlaceKind.DOCUMENTS to Environment.DIRECTORY_DOCUMENTS,
            ).map { (kind, name) -> kind to File(main, name) }
                .filter { it.second.isDirectory }
                .map { (kind, folder) -> FilePlace(kind.code, folder.name, folder.path) }
        val storage = context.getSystemService(StorageManager::class.java)
        val volumes =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                storage.storageVolumes.mapNotNull { volume -> volume.directory?.let { volume.getDescription(context) to it } }
            } else {
                listOf(Build.MODEL to main)
            }
        return usual + volumes.map { (name, root) -> FilePlace(PlaceKind.DISK.code, name, root.path, root.usableSpace) }
    }
}
