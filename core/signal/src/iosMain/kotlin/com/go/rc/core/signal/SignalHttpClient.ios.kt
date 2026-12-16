package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets

// iOS 用 Darwin 引擎（NSURLSession）：证书按系统信任，受 App Transport Security 约束（Info.plist）。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(Darwin) {
        install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
    }
