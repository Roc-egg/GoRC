package com.go.rc.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.go.rc.App

/** Windows / macOS 桌面入口（JVM）。原生引擎经 JNI 加载，见 docs/02-architecture.md §3.4。 */
fun main() =
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Go远程",
            state = rememberWindowState(width = 1120.dp, height = 720.dp),
        ) {
            App()
        }
    }
