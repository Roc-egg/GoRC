package com.go.rc.web

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.go.rc.App
import kotlinx.browser.document

/** Web 主控端入口（Kotlin/Wasm）。远程画面用浏览器 RTCPeerConnection + video 元素，见 docs/02-architecture.md §3.6。 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    ComposeViewport(requireNotNull(document.body)) { App() }
}
