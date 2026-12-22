package com.go.rc.web

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.go.rc.AppEnvironment
import com.go.rc.BrowserClipboard
import com.go.rc.WebApp
import com.go.rc.core.model.DevicePlatform
import kotlinx.browser.document
import kotlinx.browser.window

/** Web 主控端入口（Kotlin/Wasm）。远程画面用浏览器 RTCPeerConnection + video 元素，见 docs/02-architecture.md §3.6。 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    // 浏览器没有文件系统：设置与安全存储改存 IndexedDB（core:storage）。剪贴板只写（BrowserClipboard）。
    val environment =
        AppEnvironment(
            platform = DevicePlatform.WEB,
            directories = null,
            clipboard = BrowserClipboard(),
            securePage = window.location.protocol == "https:",
        )
    ComposeViewport(requireNotNull(document.body)) { WebApp(environment) }
}
