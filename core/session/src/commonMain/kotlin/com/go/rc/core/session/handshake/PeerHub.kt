package com.go.rc.core.session.handshake

import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 对端消息的收发管道（docs/03 §6.1）：经信令服务器 relay，或将来的局域网直连 WebSocket。
 * 握手与会话只依赖这个接口，测试用内存实现。
 */
interface PeerTransport {
    /** 发给 [to]；没有连上（信令离线）时返回 false。 */
    suspend fun send(
        to: DeviceId,
        message: PeerMessage,
    ): Boolean

    /** 收到的对端消息；[PeerEnvelope.from] 必须是经过认证的来源（信令服务器按已认证身份填写）。 */
    val incoming: Flow<PeerEnvelope>
}

/** 来自 [from] 的一条对端消息。 */
data class PeerEnvelope(
    val from: DeviceId,
    val message: PeerMessage,
)

/** 被控端收到的连接请求：[channel] 已登记好，后续属于这次握手的消息都会进入它。 */
class IncomingConnect(
    val connect: PeerMessage.Connect,
    val channel: PeerChannel,
)

/**
 * 把 [PeerTransport] 上的消息按（来源设备码, sessionId）分发给各次握手与会话，每个连接尝试一条独立的 [PeerChannel]。
 *
 * 为什么不让每次握手各自订阅 [PeerTransport.incoming]：SharedFlow 没有回放，订阅晚了会丢掉对方的第一条回复；
 * 集中分发时路由在发出请求之前就已登记好。
 */
class PeerHub(
    internal val transport: PeerTransport,
    scope: CoroutineScope,
) {
    private val log = Logger("handshake")
    private val mutex = Mutex()
    private val routes = mutableMapOf<RouteKey, Channel<PeerMessage>>()
    private var connectHandler: (suspend (IncomingConnect) -> Unit)? = null

    // 立即订阅（UNDISPATCHED）：构造完成时就已在收消息，不会漏掉紧随其后的回复。
    private val collector: Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incoming.collect { dispatch(it) }
        }

    /**
     * 设置被控端的连接请求处理者；为 null 时（本机不能被控，或功能关闭）直接回 `reject {not_allowed}`。
     * 处理者在分发协程上被调用，不得长时间阻塞：应当另起协程完成握手。
     */
    suspend fun setConnectHandler(handler: (suspend (IncomingConnect) -> Unit)?) {
        mutex.withLock { connectHandler = handler }
    }

    /** 主控端发起连接前登记路由，之后对方关于 [sessionId] 的回复都进入返回的管道。 */
    suspend fun open(
        peer: DeviceId,
        sessionId: String,
    ): PeerChannel {
        val inbox = Channel<PeerMessage>(INBOX_CAPACITY)
        mutex.withLock { routes[RouteKey(peer, sessionId)] = inbox }
        return PeerChannel(peer, sessionId, this, inbox)
    }

    /** 停止收消息（应用退出时）。 */
    fun close() {
        collector.cancel()
    }

    internal suspend fun unregister(
        peer: DeviceId,
        sessionId: String,
    ) {
        mutex.withLock { routes.remove(RouteKey(peer, sessionId)) }?.close()
    }

    private suspend fun dispatch(envelope: PeerEnvelope) {
        val message = envelope.message
        val key = RouteKey(envelope.from, message.sessionId)
        var handler: (suspend (IncomingConnect) -> Unit)? = null
        var newChannel: PeerChannel? = null
        val existing =
            mutex.withLock {
                val route = routes[key]
                if (route == null && message is PeerMessage.Connect) {
                    handler = connectHandler
                    if (handler != null) {
                        // 先登记路由再交给处理者：对方紧接着发来的消息不会因处理者还没准备好而丢失。
                        val inbox = Channel<PeerMessage>(INBOX_CAPACITY)
                        routes[key] = inbox
                        newChannel = PeerChannel(envelope.from, message.sessionId, this, inbox)
                    }
                }
                route
            }
        when {
            existing != null -> {
                // 管道满（对端在刷消息）时丢弃：握手按超时失败，会话按 seq 规则处理。
                if (existing.trySend(message).isFailure) log.w { "丢弃来自 ${envelope.from} 的对端消息：接收队列已满" }
            }

            message is PeerMessage.Connect -> {
                val channel = newChannel
                val onConnect = handler
                if (channel != null && onConnect != null) {
                    log.i { "收到 ${envelope.from} 的连接请求（会话 ${Redact.sessionId(message.sessionId)}）" }
                    onConnect(IncomingConnect(message, channel))
                } else {
                    log.i { "本机不接受被控，拒绝 ${envelope.from} 的连接请求" }
                    transport.send(envelope.from, PeerMessage.Reject(message.sessionId, RejectReason.NOT_ALLOWED))
                }
            }

            else -> {
                log.d { "忽略不属于任何会话的对端消息（来自 ${envelope.from}）" }
            }
        }
    }

    private data class RouteKey(
        val peer: DeviceId,
        val sessionId: String,
    )

    private companion object {
        const val INBOX_CAPACITY = 256
    }
}

/** 与某个对端、某次连接尝试（[sessionId]）之间的消息管道。 */
class PeerChannel internal constructor(
    val peer: DeviceId,
    val sessionId: String,
    private val hub: PeerHub,
    private val inbox: Channel<PeerMessage>,
) {
    suspend fun send(message: PeerMessage): Boolean = hub.transport.send(peer, message)

    /** 下一条消息；超时返回 null，管道已关闭时也返回 null。 */
    suspend fun receive(timeoutMillis: Long): PeerMessage? = withTimeoutOrNull(timeoutMillis) { inbox.receiveCatching().getOrNull() }

    /** 不限时地等待下一条消息；管道关闭时返回 null。 */
    suspend fun receive(): PeerMessage? = inbox.receiveCatching().getOrNull()

    /** 注销路由；之后到达的消息被丢弃。 */
    suspend fun close() {
        hub.unregister(peer, sessionId)
    }
}
