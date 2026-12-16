package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets

// iOS 用 Darwin 引擎（NSURLSession）：证书按系统信任，受 App Transport Security 约束（Info.plist）。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(Darwin) {
        // 不设置 maxFrameSize：OkHttp、Darwin、浏览器引擎不支持该选项，设置后建连即抛 WebSocketException；
        // 消息大小改由 KtorSignalConnection 在收到后检查（MAX_FRAME_BYTES）。
        install(WebSockets)
    }
