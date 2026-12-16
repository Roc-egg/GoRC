package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.plugins.websocket.WebSockets

// 浏览器 WebSocket；证书由浏览器校验。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(Js) {
        install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
    }
