package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets

// 鸿蒙只有社区版 CIO 引擎有 ohosArm64 构件（docs/05 §11）。
internal actual fun signalHttpClient(): HttpClient =
    HttpClient(CIO) {
        install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
    }
