package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.plugins.websocket.WebSockets

// 浏览器 WebSocket；证书由浏览器校验。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(Js) {
        // 不设置 maxFrameSize：OkHttp、Darwin、浏览器引擎不支持该选项，设置后建连即抛 WebSocketException；
        // 消息大小改由 KtorSignalConnection 在收到后检查（MAX_FRAME_BYTES）。
        install(WebSockets)
    }
