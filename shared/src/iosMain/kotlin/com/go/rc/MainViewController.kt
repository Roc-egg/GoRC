package com.go.rc

import androidx.compose.ui.window.ComposeUIViewController
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSSearchPathDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIViewController

/** 供 SwiftUI 宿主（iosApp/iosApp/ContentView.swift）嵌入的共享 Compose 控制器。 */
@Suppress("FunctionName")
fun MainViewController(): UIViewController {
    // 沙箱内的 Application Support 不会被系统清理，Caches 可能被清理，正好对应数据与缓存。
    val environment =
        AppEnvironment(
            platform = DevicePlatform.IOS,
            directories =
                AppDirectories(
                    dataDir = userDirectory(NSApplicationSupportDirectory),
                    cacheDir = userDirectory(NSCachesDirectory),
                ),
        )
    return ComposeUIViewController { App(environment) }
}

private fun userDirectory(directory: NSSearchPathDirectory): String =
    requireNotNull(NSSearchPathForDirectoriesInDomains(directory, NSUserDomainMask, true).firstOrNull() as? String) {
        "取不到应用沙箱目录 $directory"
    }
