package com.go.rc.server

import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

/** `GET /v1/info` 的响应：客户端据此确认服务器支持的协议版本。 */
@Serializable
data class ServerInfo(
    val name: String,
    val version: String,
    val protocol: Int,
)

/**
 * 信令服务的 Ktor 模块（docs/02-architecture.md §7）。
 *
 * 当前只有健康检查与版本信息；设备登记、在线查询与 `/v1/signal` WebSocket 转发在批次 B2 实现。
 */
fun Application.gorcModule() {
    install(ContentNegotiation) { json(ProtocolJson) }
    val version = System.getProperty("gorc.version") ?: "dev"
    routing {
        get("/healthz") { call.respondText("ok") }
        get("/v1/info") {
            call.respond(ServerInfo(name = "GoRC signaling server", version = version, protocol = ProtocolVersion.CURRENT))
        }
    }
}
