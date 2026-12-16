package com.go.rc

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** 供 SwiftUI 宿主（iosApp/iosApp/ContentView.swift）嵌入的共享 Compose 控制器。 */
@Suppress("FunctionName")
fun MainViewController(): UIViewController = ComposeUIViewController { App() }
