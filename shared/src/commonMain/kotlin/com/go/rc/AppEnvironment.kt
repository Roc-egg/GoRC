package com.go.rc

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories

/**
 * 宿主传给共享界面的运行环境。平台与目录只能由宿主取得（Android 的 Context、鸿蒙的应用上下文、iOS 的沙箱），
 * 共享代码不自行推断。
 */
data class AppEnvironment(
    /** 本机平台；决定能力矩阵（docs/01 §4），例如本机能否被控。 */
    val platform: DevicePlatform,
    /** 应用私有目录；浏览器没有文件系统，为 null，数据改存 IndexedDB。 */
    val directories: AppDirectories?,
)
