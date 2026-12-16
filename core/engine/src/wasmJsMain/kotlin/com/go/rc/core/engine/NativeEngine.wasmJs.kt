package com.go.rc.core.engine

import com.go.rc.core.log.LogLevel

// 浏览器没有原生引擎：传输用 RTCPeerConnection（B4），密码学用 WebCrypto + @noble（B3）。
internal actual fun loadPlatformEngine(): NativeEngine? = null

internal actual fun configurePlatformEngineLog(minLevel: LogLevel) = Unit
