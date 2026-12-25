package com.go.rc.core.signal

import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/**
 * 被控端的直连信令（ADR-024，docs/03 §10）：Ktor CIO 在 0.0.0.0 上承载 `/v1/lan`，连接进来先检查来源地址与频率。
 * 能被控的平台共用；发布与浏览（mDNS）各平台不同，在 [LanNetwork] 的实现里。
 */
class LanSignalServer {
    private val log = Logger("lan")
    private val mutex = Mutex()
    private val limiter = LanConnectionLimiter()
    private val limiterMutex = Mutex()
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var serverPort = 0
    private var connectionHandler: (suspend (LanInbound) -> Unit)? = null

    /**
     * 端口被占用时，Ktor 除了让 startSuspend 失败，还会在自己的协程里再抛一次同样的异常；没人接住的话 Android 会直接结束应用
     * （2026-12-24 真机出现过）。失败已经由 [start] 处理，这里只记调试日志。
     */
    private val failures = SupervisorJob() + CoroutineExceptionHandler { _, e -> log.d { "监听协程结束：${e::class.simpleName}" } }

    /** 先试 [preferredPort]，被占用时由系统分配；返回实际端口，失败返回 null。已在监听时返回当前端口。 */
    suspend fun start(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? =
        mutex.withLock {
            if (server != null) return@withLock serverPort
            connectionHandler = onConnection
            for (port in listOf(preferredPort, 0).distinct()) {
                val created =
                    CoroutineScope(failures).embeddedServer(CIO, port = port, host = "0.0.0.0", parentCoroutineContext = failures) {
                        lanModule(onConnection)
                    }
                try {
                    created.startSuspend(wait = false)
                    serverPort =
                        created.engine
                            .resolvedConnectors()
                            .first()
                            .port
                    server = created
                    log.i { "局域网直连在端口 $serverPort 上监听" }
                    return@withLock serverPort
                } catch (e: Exception) {
                    log.w(e) { "局域网直连无法在端口 $port 上监听" }
                    runCatching { created.stop(0, 0) }
                }
            }
            null
        }

    /**
     * 没有连接时重新监听，返回端口；没有在监听、或正有连接时返回 null。iOS 把应用挂起后会收回监听的套接字，回到前台时表面上还在监听，
     * 其实已经没人应答。
     */
    suspend fun restartIfIdle(): Int? {
        val handler = connectionHandler ?: return null
        val port = mutex.withLock { serverPort.takeIf { server != null } } ?: return null
        if (limiterMutex.withLock { limiter.active } > 0) return null
        stop()
        return start(port, handler)
    }

    suspend fun stop() {
        val stopping = mutex.withLock { server.also { server = null } } ?: return
        stopping.stopSuspend(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
        log.i { "局域网直连已停止监听" }
    }

    private fun Application.lanModule(onConnection: suspend (LanInbound) -> Unit) {
        install(WebSockets) {
            // 对方掉线（关机、断网）时 30 秒内释放连接。
            pingPeriodMillis = PING_PERIOD_MILLIS
            timeoutMillis = PING_PERIOD_MILLIS
            maxFrameSize = MAX_LAN_FRAME_BYTES
            masking = false
        }
        routing {
            webSocket(LanAddress.PATH) {
                val host = call.request.local.remoteAddress
                val port = call.request.local.remotePort
                if (!limiterMutex.withLock { limiter.admit(host) }) {
                    log.i { "拒绝来自 ${Redact.ip(host)} 的局域网连接：来源或频率不符合要求" }
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, ""))
                    return@webSocket
                }
                try {
                    onConnection(LanInbound(host, port, KtorSignalConnection(this)))
                } finally {
                    withContext(NonCancellable) { limiterMutex.withLock { limiter.release() } }
                }
            }
        }
    }

    private companion object {
        const val PING_PERIOD_MILLIS = 15_000L
        const val MAX_LAN_FRAME_BYTES = 64L * 1024
        const val STOP_GRACE_MILLIS = 0L
        const val STOP_TIMEOUT_MILLIS = 1_000L
    }
}

/**
 * 直连信令的来源与频率限制（docs/03 §10）：只接受局域网地址；同一 IP 每分钟最多 [perMinute] 次新连接；同时最多 [maxConcurrent] 条。
 * 口令猜测另由被控端的锁定策略按主控端身份计数；对方每次换身份也绕不过这里按 IP 的频率限制。
 * 不是线程安全的：由 [LanSignalServer] 加锁调用。
 */
internal class LanConnectionLimiter(
    private val perMinute: Int = 10,
    private val maxConcurrent: Int = 8,
    private val clock: () -> Long = monotonicMillis(),
) {
    private val recent = mutableMapOf<String, ArrayDeque<Long>>()
    var active = 0
        private set

    fun admit(host: String): Boolean {
        if (!SignalUrl.isLocalHost(host)) return false
        if (active >= maxConcurrent) return false
        val now = clock()
        val times = recent.getOrPut(host) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() >= WINDOW_MILLIS) times.removeFirst()
        if (times.size >= perMinute) return false
        times.addLast(now)
        active++
        // 偶尔清掉早已过期的来源，免得表无限增长。
        if (recent.size > MAX_TRACKED_HOSTS) recent.entries.removeAll { (_, list) -> list.all { now - it >= WINDOW_MILLIS } }
        return true
    }

    fun release() {
        if (active > 0) active--
    }

    private companion object {
        const val WINDOW_MILLIS = 60_000L
        const val MAX_TRACKED_HOSTS = 256
    }
}

/** 单调时钟：系统时间被改动时，频率限制不会失效或一直不解除。 */
private fun monotonicMillis(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
