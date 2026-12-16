package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets

// Android 与桌面 JVM 共用 OkHttp：按系统证书信任库校验 TLS，WebSocket 实现成熟。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(OkHttp) {
        // 不设置 maxFrameSize：OkHttp、Darwin、浏览器引擎不支持该选项，设置后建连即抛 WebSocketException；
        // 消息大小改由 KtorSignalConnection 在收到后检查（MAX_FRAME_BYTES）。
        install(WebSockets)
    }
