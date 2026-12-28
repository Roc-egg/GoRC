package com.go.rc.web

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.go.rc.AppEnvironment
import com.go.rc.BrowserClipboard
import com.go.rc.BrowserPictureOverlay
import com.go.rc.WebApp
import com.go.rc.core.model.DevicePlatform
import com.go.rc.update.browserWebUpdate
import kotlinx.browser.document
import kotlinx.browser.window

/** Web 主控端入口（Kotlin/Wasm）。远程画面用浏览器 RTCPeerConnection + video 元素，见 docs/02-architecture.md §3.6。 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    // 浏览器没有文件系统：设置与安全存储改存 IndexedDB（core:storage）。剪贴板只写（BrowserClipboard）。
    val environment =
        AppEnvironment(
            webUpdate = browserWebUpdate(),
            platform = DevicePlatform.WEB,
            directories = null,
            clipboard = BrowserClipboard(),
            pictureOverlay = BrowserPictureOverlay,
            securePage = window.location.protocol == "https:",
            secureContext = isSecureContext(),
        )
    ComposeViewport(requireNotNull(document.body)) { WebApp(environment) }
}

/** 浏览器是否提供 WebCrypto 等只给安全上下文的接口：https 与本机 localhost 为 true，`http://<局域网 IP>` 为 false。 */
private fun isSecureContext(): Boolean = js("globalThis.isSecureContext === true")
