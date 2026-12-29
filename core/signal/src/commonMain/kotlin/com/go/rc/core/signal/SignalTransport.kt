package com.go.rc.core.signal

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow

/** 一条 WebSocket 文本连接；每条文本帧是一条 JSON（服务器信令为 `SignalMessage`，docs/03 §5.1；局域网直连见 §10）。 */
interface SignalConnection {
    /** 收到的文本帧；对方关闭时正常结束，网络错误时抛出异常。只能收集一次。 */
    val incoming: Flow<String>

    /** 连接已经断开时抛出异常（不是 CancellationException，那只表示调用方自己被取消）。 */
    suspend fun send(text: String)

    suspend fun close()
}

/** 建立信令 WebSocket 连接。单元测试用假实现，应用里用 [KtorSignalTransport]。 */
fun interface SignalTransport {
    suspend fun connect(endpoint: String): SignalConnection
}

/**
 * Ktor 客户端实现。引擎按平台选择（[signalHttpClient]）：Android 与桌面 OkHttp、iOS Darwin、Web 浏览器 WebSocket、
 * 鸿蒙社区版 CIO。TLS 证书由各引擎按系统信任库校验。
 */
class KtorSignalTransport internal constructor(
    private val client: HttpClient,
) : SignalTransport,
    AutoCloseable {
    override suspend fun connect(endpoint: String): SignalConnection =
        KtorSignalConnection(closedAsFailure { client.webSocketSession(endpoint) })

    override fun close() {
        client.close()
    }
}

/** 当前平台的信令传输。 */
fun ktorSignalTransport(): KtorSignalTransport = KtorSignalTransport(signalHttpClient())

/** 单条信令消息上限 64 KiB（docs/03 §5.3），帧上限稍大一些；超过的帧在 [KtorSignalConnection] 里丢弃。 */
internal const val MAX_FRAME_BYTES = 128L * 1024

/** 平台实现：带 [WebSockets] 插件的 HttpClient。 */
internal expect fun signalHttpClient(): HttpClient

/** 客户端与（局域网直连的）服务端会话共用。 */
internal class KtorSignalConnection(
    private val session: DefaultWebSocketSession,
) : SignalConnection {
    // 超过上限的文本帧直接丢弃：不是所有引擎都支持在协议层设置帧上限（见 signalHttpClient）。
    override val incoming: Flow<String> =
        session.incoming
            .receiveAsFlow()
            .mapNotNull { frame -> (frame as? Frame.Text)?.takeIf { it.data.size <= MAX_FRAME_BYTES }?.readText() }
            .catch { cause -> closedAsFailure { throw cause } }

    override suspend fun send(text: String) {
        closedAsFailure { session.send(Frame.Text(text)) }
    }

    override suspend fun close() {
        session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
    }
}

/** 连接已经断开。 */
internal class SignalConnectionClosedException(
    cause: Throwable,
) : Exception("连接已断开", cause)

/**
 * 对方关闭连接后，Ktor 用 CancellationException 报告“已经关了”。原样往外抛，会被当成调用方自己被取消：协程不声不响地结束，
 * 不报错也不重连。真的被取消时照常抛出。
 */
internal suspend fun <T> closedAsFailure(block: suspend () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw SignalConnectionClosedException(e)
    }
