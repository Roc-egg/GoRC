package com.go.rc.core.engine

// 浏览器没有原生引擎：Web 主控端的传输与画面走 RTCPeerConnection 与 <video>（docs/02 §3.6，B8）。
internal actual fun platformEngineRtc(): EngineRtc? = null
