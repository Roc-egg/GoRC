package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow

/** 一条 WebSocket 二进制连接（公共服务器上的 MQTT，docs/03 §5.4）。约定与 [SignalConnection] 相同。 */
internal interface BinaryConnection {
    val incoming: Flow<ByteArray>

    suspend fun send(bytes: ByteArray)

    suspend fun close()
}

internal fun interface BinaryTransport {
    suspend fun connect(url: String): BinaryConnection
}

internal class KtorMqttTransport(
    private val client: HttpClient,
) : BinaryTransport {
    override suspend fun connect(url: String): BinaryConnection =
        KtorBinaryConnection(
            closedAsFailure {
                // 标准要求声明子协议 mqtt，多数服务器没有它就拒绝（MQTT 3.1.1 §6.0）。
                client.webSocketSession(url) { header(HttpHeaders.SecWebSocketProtocol, "mqtt") }
            },
        )
}

private class KtorBinaryConnection(
    private val session: DefaultWebSocketSession,
) : BinaryConnection {
    override val incoming: Flow<ByteArray> =
        session.incoming
            .receiveAsFlow()
            .mapNotNull { frame -> (frame as? Frame.Binary)?.readBytes() }
            .catch { cause -> closedAsFailure { throw cause } }

    override suspend fun send(bytes: ByteArray) {
        closedAsFailure { session.send(Frame.Binary(fin = true, bytes)) }
    }

    override suspend fun close() {
        session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
    }
}
