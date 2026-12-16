package com.go.rc.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.go.rc.App
import com.go.rc.AppEnvironment
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.storage.AppDirectories
import java.io.File

/** Windows / macOS 桌面入口（JVM）。原生引擎经 JNI 加载，见 docs/02-architecture.md §3.4。 */
fun main() {
    val environment = desktopEnvironment()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Go远程",
            state = rememberWindowState(width = 1120.dp, height = 720.dp),
        ) {
            App(environment)
        }
    }
}

/**
 * 按操作系统选平台与目录：
 * - Windows：数据 `%APPDATA%\GoRC`（随漫游配置），缓存 `%LOCALAPPDATA%\GoRC\Cache`（只在本机）；
 * - macOS：`~/Library/Application Support/GoRC` 与 `~/Library/Caches/GoRC`。
 *
 * 其他系统（如开发者的 Linux）不在支持范围（docs/01 §4），按 macOS 的能力运行，目录遵循 XDG。
 */
private fun desktopEnvironment(): AppEnvironment {
    val home = System.getProperty("user.home")
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("windows") -> {
            val roaming = System.getenv("APPDATA") ?: File(home, "AppData/Roaming").path
            val local = System.getenv("LOCALAPPDATA") ?: File(home, "AppData/Local").path
            AppEnvironment(
                platform = DevicePlatform.WINDOWS,
                directories = AppDirectories(File(roaming, APP_DIR).path, File(File(local, APP_DIR), "Cache").path),
            )
        }

        os.startsWith("mac") -> {
            AppEnvironment(
                platform = DevicePlatform.MACOS,
                directories =
                    AppDirectories(
                        dataDir = File(home, "Library/Application Support/$APP_DIR").path,
                        cacheDir = File(home, "Library/Caches/$APP_DIR").path,
                    ),
            )
        }

        else -> {
            val data = System.getenv("XDG_DATA_HOME") ?: File(home, ".local/share").path
            val cache = System.getenv("XDG_CACHE_HOME") ?: File(home, ".cache").path
            AppEnvironment(
                platform = DevicePlatform.MACOS,
                directories = AppDirectories(File(data, APP_DIR).path, File(cache, APP_DIR).path),
            )
        }
    }
}

private const val APP_DIR = "GoRC"
