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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 被控端的直连信令（ADR-024，docs/03 §10）：Ktor CIO 在 0.0.0.0 上承载 `/v1/lan`，连接进来先检查来源地址与频率。
 * 桌面与 Android 共用；发布与浏览（mDNS）各平台不同，在 [LanNetwork] 的实现里。
 */
internal class LanSignalServer {
    private val log = Logger("lan")
    private val mutex = Mutex()
    private val limiter = LanConnectionLimiter()
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var serverPort = 0

    /** 先试 [preferredPort]，被占用时由系统分配；返回实际端口，失败返回 null。已在监听时返回当前端口。 */
    suspend fun start(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? =
        mutex.withLock {
            if (server != null) return@withLock serverPort
            for (port in listOf(preferredPort, 0).distinct()) {
                val created = embeddedServer(CIO, port = port, host = "0.0.0.0") { lanModule(onConnection) }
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

    suspend fun stop() {
        val stopping = mutex.withLock { server.also { server = null } } ?: return
        withContext(Dispatchers.IO) { stopping.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS) }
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
                if (!limiter.admit(host)) {
                    log.i { "拒绝来自 ${Redact.ip(host)} 的局域网连接：来源或频率不符合要求" }
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, ""))
                    return@webSocket
                }
                try {
                    onConnection(LanInbound(host, port, KtorSignalConnection(this)))
                } finally {
                    limiter.release()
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
 */
internal class LanConnectionLimiter(
    private val perMinute: Int = 10,
    private val maxConcurrent: Int = 8,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val recent = mutableMapOf<String, ArrayDeque<Long>>()
    private var active = 0

    @Synchronized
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

    @Synchronized
    fun release() {
        if (active > 0) active--
    }

    private companion object {
        const val WINDOW_MILLIS = 60_000L
        const val MAX_TRACKED_HOSTS = 256
    }
}

/**
 * 可用于局域网发现的 IPv4 地址：开启、支持组播、不是回环与点对点隧道（VPN、代理软件的 TUN 网卡），
 * 也不是常见的虚拟机、容器网卡与手机的蜂窝网卡（运营商也用 10/8）；地址在私有网段（10/8、172.16/12、192.168/16）。
 */
internal fun lanInterfaceAddresses(): List<Inet4Address> =
    try {
        NetworkInterface
            .getNetworkInterfaces()
            .toList()
            .filter { networkInterface ->
                runCatching {
                    networkInterface.isUp &&
                        !networkInterface.isLoopback &&
                        !networkInterface.isPointToPoint &&
                        !networkInterface.isVirtual &&
                        networkInterface.supportsMulticast() &&
                        !networkInterface.looksVirtual()
                }.getOrDefault(false)
            }.flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
    } catch (_: Exception) {
        emptyList()
    }

private val VIRTUAL_NAME_PREFIXES =
    listOf("docker", "veth", "vmnet", "vboxnet", "utun", "awdl", "llw", "bridge", "tun", "tap", "zt", "rmnet", "ccmni", "pdp")
private val VIRTUAL_DISPLAY_NAMES =
    listOf("virtualbox", "vmware", "hyper-v", "vethernet", "wsl", "tap-windows", "zerotier", "tailscale", "wireguard", "loopback")

private fun NetworkInterface.looksVirtual(): Boolean {
    val lowerName = name.lowercase()
    val lowerDisplay = displayName.orEmpty().lowercase()
    return VIRTUAL_NAME_PREFIXES.any { lowerName.startsWith(it) } || VIRTUAL_DISPLAY_NAMES.any { it in lowerDisplay }
}
