package com.go.rc.server

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty

/** 信令服务默认端口；生产环境前置 TLS 反向代理对外提供 443（docs/02-architecture.md §7）。 */
const val DEFAULT_PORT = 21880

/** 信令服务入口；端口可用环境变量 `GORC_PORT` 覆盖。 */
fun main() {
    val port = System.getenv("GORC_PORT")?.toIntOrNull() ?: DEFAULT_PORT
    embeddedServer(Netty, port = port, host = "0.0.0.0") { gorcModule() }.start(wait = true)
}
