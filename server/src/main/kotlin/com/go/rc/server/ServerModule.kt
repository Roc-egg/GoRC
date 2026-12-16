package com.go.rc.server

import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** `GET /v1/info` 的响应：客户端据此确认服务器支持的协议版本。 */
@Serializable
data class ServerInfo(
    val name: String,
    val version: String,
    val protocol: Int,
)

/**
 * 信令服务的 Ktor 模块（docs/02-architecture.md §7）：健康检查、版本信息与 `WS /v1/signal`。
 *
 * `/metrics` 不在这里，由 [main] 在单独的内网端口提供。参数默认值面向测试（内存数据库、内存指标）。
 */
fun Application.gorcModule(
    config: ServerConfig = ServerConfig(),
    meterRegistry: MeterRegistry = SimpleMeterRegistry(),
) {
    install(ContentNegotiation) { json(ProtocolJson) }
    install(WebSockets) {
        // relay 负载上限 64 KiB，base64url 后约 86 KiB，再加 JSON 外壳；超过的帧直接断开连接。
        maxFrameSize = MAX_FRAME_BYTES
    }
    val version = System.getProperty("gorc.version") ?: "dev"
    val devices = DeviceRegistry(config.databasePath)
    val service = SignalService(config, devices, SignalMetrics(meterRegistry))
    monitor.subscribe(ApplicationStopped) { devices.close() }
    launch {
        while (isActive) {
            delay(PURGE_INTERVAL_MILLIS)
            service.purge()
        }
    }
    routing {
        get("/healthz") { call.respondText("ok") }
        get("/v1/info") {
            call.respond(ServerInfo(name = "GoRC signaling server", version = version, protocol = ProtocolVersion.CURRENT))
        }
        webSocket("/v1/signal") { service.handle(this) }
    }
}

private const val MAX_FRAME_BYTES = 128L * 1024
private const val PURGE_INTERVAL_MILLIS = 60_000L
