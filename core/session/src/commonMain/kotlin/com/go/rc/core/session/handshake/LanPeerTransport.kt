package com.go.rc.core.session.handshake

import com.go.rc.core.log.Logger
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanInbound
import com.go.rc.core.signal.SignalConnection
import com.go.rc.core.signal.SignalTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 主控端打开局域网连接的结果。 */
sealed interface LanOpenResult {
    /** 已连上并读到对方的 `lan-hello`；用完（握手失败或会话结束）后调用 [LanPeerTransport.close]。 */
    class Opened(
        val address: PeerAddress.Lan,
        val hello: LanMessage.Hello,
    ) : LanOpenResult

    /** 连不上、超时，或对方第一帧不是 `lan-hello`（不是 Go远程，或对方已关闭局域网直连）。 */
    data object Unreachable : LanOpenResult

    /** 对方的协议主版本与本机不同。 */
    data object Incompatible : LanOpenResult
}

/**
 * 局域网直连信令（docs/03 §10）上的 [PeerTransport]：每条 WebSocket 连接对应一个 [PeerAddress.Lan]。
 * - 被控端：[accept] 处理一条入站连接的整个生命周期，先发 `lan-hello`，再把收到的 [PeerMessage] 交给 [PeerHub]；
 * - 主控端：[open] 建连并读出 `lan-hello`，之后同样经 [PeerHub] 握手；握手失败或会话结束时 [close]。
 *
 * [PeerEnvelope.from] 由连接决定，不取自消息内容；收到格式不对的帧直接丢弃。
 */
class LanPeerTransport(
    /** 主控端建连用；只做被控端时可以为 null。 */
    private val client: SignalTransport?,
    /** 被控端的 `lan-hello`；为 null 时（本机不接受被控）不接受入站连接。 */
    private val hello: suspend () -> LanMessage.Hello?,
    private val scope: CoroutineScope,
    private val timeouts: LanTimeouts = LanTimeouts(),
) : PeerTransport {
    private val log = Logger("lan")
    private val mutex = Mutex()
    private val connections = mutableMapOf<PeerAddress.Lan, Link>()
    private var nextConnection = 1L

    // PeerHub 在构造时就订阅；消息只在网络上有动静之后才会出现，不会早于订阅。
    private val mutableIncoming = MutableSharedFlow<PeerEnvelope>(extraBufferCapacity = INCOMING_BUFFER)
    override val incoming: Flow<PeerEnvelope> = mutableIncoming.asSharedFlow()

    override suspend fun send(
        to: PeerAddress,
        message: PeerMessage,
    ): Boolean {
        val link = (to as? PeerAddress.Lan)?.let { mutex.withLock { connections[it] } } ?: return false
        return try {
            link.connection.send(ProtocolJson.encodeToString(PeerMessage.serializer(), message))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.d { "发往 $to 失败：${e::class.simpleName}" }
            false
        }
    }

    /**
     * 被控端：一条入站连接从建立到关闭（LanNetwork 的 onConnection 回调）。连接后 [LanTimeouts.firstMessageMillis] 内
     * 没有收到任何对端消息即断开，免得空连接占着名额（docs/03 §10）。
     */
    suspend fun accept(inbound: LanInbound) {
        val connection = inbound.connection
        val greeting = hello()
        if (greeting == null) {
            connection.close()
            return
        }
        val address = register(inbound.remoteHost, inbound.remotePort, connection, job = null)
        log.i { "接受局域网连接 $address" }
        val firstMessage = CompletableDeferred<Unit>()
        val watchdog =
            scope.launch {
                delay(timeouts.firstMessageMillis)
                if (!firstMessage.isCompleted) {
                    log.i { "$address 连接后一直没有发起连接请求，断开" }
                    connection.close()
                }
            }
        try {
            connection.send(ProtocolJson.encodeToString(LanMessage.serializer(), greeting))
            connection.incoming.collect { text ->
                firstMessage.complete(Unit)
                deliver(address, text)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.d { "$address 连接中断：${e::class.simpleName}" }
        } finally {
            watchdog.cancel()
            withContext(NonCancellable) {
                unregister(address)
                runCatching { connection.close() }
            }
            log.i { "局域网连接 $address 已关闭" }
        }
    }

    /** 主控端：连到 [target] 并读出 `lan-hello`。 */
    suspend fun open(target: LanAddress): LanOpenResult {
        val transport = client ?: return LanOpenResult.Unreachable
        val connection = connectWithRetry(transport, target) ?: return LanOpenResult.Unreachable
        val firstFrame = CompletableDeferred<String?>()
        lateinit var address: PeerAddress.Lan
        val reader =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    connection.incoming.collect { text ->
                        if (!firstFrame.isCompleted) firstFrame.complete(text) else deliver(address, text)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.d { "$address 连接中断：${e::class.simpleName}" }
                } finally {
                    firstFrame.complete(null)
                    withContext(NonCancellable) { unregister(address) }
                }
            }
        address = register(target.host, target.port, connection, reader)
        reader.start()
        val greeting =
            withTimeoutOrNull(timeouts.helloMillis) { firstFrame.await() }?.let { text ->
                try {
                    ProtocolJson.decodeFromString(LanMessage.serializer(), text) as? LanMessage.Hello
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        return when {
            greeting == null -> {
                close(address)
                LanOpenResult.Unreachable
            }

            greeting.protocol != ProtocolVersion.CURRENT -> {
                close(address)
                LanOpenResult.Incompatible
            }

            else -> {
                log.i { "已连上局域网设备 $address" }
                LanOpenResult.Opened(address, greeting)
            }
        }
    }

    /**
     * 建连，报错时稍等再试。Wi-Fi 上的广播没有重传，几次 ARP 询问恰好都丢了，系统两三秒就报“主机不可达”，而对方其实在线，
     * 再试一次通常就能连上（2026-12-22 真机遇到）。超时不重试：多半是地址不在本网段，应尽快告诉用户或改经服务器。
     */
    private suspend fun connectWithRetry(
        transport: SignalTransport,
        target: LanAddress,
    ): SignalConnection? {
        repeat(timeouts.connectAttempts) { attempt ->
            if (attempt > 0) delay(timeouts.retryDelayMillis)
            try {
                val connection = withTimeoutOrNull(timeouts.connectMillis) { transport.connect(target.endpoint) }
                if (connection == null) log.i { "连不上局域网设备：超时" }
                return connection
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.i { "连不上局域网设备（第 ${attempt + 1} 次）：${e::class.simpleName}" }
            }
        }
        return null
    }

    /** 关闭一条连接（主控端握手失败或会话结束时）。 */
    suspend fun close(address: PeerAddress.Lan) {
        val link = mutex.withLock { connections.remove(address) } ?: return
        runCatching { link.connection.close() }
        link.job?.cancel()
    }

    private suspend fun register(
        host: String,
        port: Int,
        connection: SignalConnection,
        job: Job?,
    ): PeerAddress.Lan =
        mutex.withLock {
            val address = PeerAddress.Lan(host, port, nextConnection++)
            connections[address] = Link(connection, job)
            address
        }

    private suspend fun unregister(address: PeerAddress.Lan) {
        mutex.withLock { connections.remove(address) }
    }

    private suspend fun deliver(
        from: PeerAddress.Lan,
        text: String,
    ) {
        val message =
            try {
                ProtocolJson.decodeFromString(PeerMessage.serializer(), text)
            } catch (_: IllegalArgumentException) {
                log.d { "丢弃 $from 发来的无法解析的帧" }
                return
            }
        mutableIncoming.emit(PeerEnvelope(from, message))
    }

    private class Link(
        val connection: SignalConnection,
        /** 主控端读取帧的协程；被控端由 [accept] 自己读取，为 null。 */
        val job: Job?,
    )

    private companion object {
        const val INCOMING_BUFFER = 256
    }
}

/** 局域网直连的超时与建连重试（docs/03 §10）。 */
data class LanTimeouts(
    /** 每次建连的超时。 */
    val connectMillis: Long = 5_000,
    /** 建连报错时最多尝试几次（含第一次）；超时不重试。 */
    val connectAttempts: Int = 3,
    val retryDelayMillis: Long = 500,
    val helloMillis: Long = 5_000,
    val firstMessageMillis: Long = 30_000,
)

/** 把服务器 relay 与局域网直连合成一个 [PeerTransport]：按地址类型发送，两边收到的消息合并交给同一个 [PeerHub]。 */
class MultiPeerTransport(
    private val relay: PeerTransport?,
    private val lan: PeerTransport?,
) : PeerTransport {
    override suspend fun send(
        to: PeerAddress,
        message: PeerMessage,
    ): Boolean =
        when (to) {
            is PeerAddress.Relay -> relay?.send(to, message) ?: false
            is PeerAddress.Lan -> lan?.send(to, message) ?: false
        }

    override val incoming: Flow<PeerEnvelope> = merge(*listOfNotNull(relay?.incoming, lan?.incoming).toTypedArray())
}
