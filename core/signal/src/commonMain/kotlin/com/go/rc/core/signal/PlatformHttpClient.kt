package com.go.rc.core.signal

import io.ktor.client.HttpClient

/** 普通 HTTPS 请求（检查更新，ADR-037）用的客户端；引擎、证书校验与信令连接相同。用完要关闭。 */
fun platformHttpClient(): HttpClient = signalHttpClient()
