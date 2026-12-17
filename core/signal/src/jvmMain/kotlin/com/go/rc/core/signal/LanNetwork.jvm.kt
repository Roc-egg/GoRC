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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

actual fun platformLanNetwork(): LanNetwork? = JvmLanNetwork()

/**
 * 桌面（Windows、macOS）的局域网发现与直连信令（ADR-024，docs/02 §5.4）：
 * - Ktor CIO 在 0.0.0.0 上承载 `/v1/lan`，连接进来先检查来源地址与频率（docs/03 §10）；
 * - JmDNS 在每块局域网网卡上各开一个实例：单个实例只绑一块网卡，有虚拟网卡、VPN 时容易选错；每 30 秒复查一次网卡。
 *
 * JmDNS 的创建与关闭会阻塞（探测、发送告别包），都放在 IO 线程上，并由 [mutex] 串行。
 */
internal class JvmLanNetwork : LanNetwork {
    init {
        // JmDNS 的记录 TTL 默认 1 小时：本机被强制结束、来不及发告别包时，别人的列表里要过一小时才消失。
        // 改为 2 分钟（JmDNS 每隔半个 TTL 续一次）。必须在第一次用到 JmDNS 之前设置，它在类初始化时读取。
        if (System.getProperty(JMDNS_TTL_PROPERTY) == null) System.setProperty(JMDNS_TTL_PROPERTY, JMDNS_TTL_SECONDS.toString())
    }

    private val log = Logger("lan")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val limiter = LanConnectionLimiter()

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var serverPort = 0

    private val instances = mutableMapOf<InetAddress, JmDNS>()
    private val registered = mutableMapOf<InetAddress, ServiceInfo>()
    private var advertisement: LanAdvertisement? = null
    private var browsing = false
    private var refreshJob: Job? = null

    /** 键：网卡地址 + 服务实例名；同一设备经多块网卡被发现时按指纹去重。 */
    private val found = ConcurrentHashMap<String, LanDevice>()
    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())
    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    // ---- 直连信令 ----------------------------------------------------------------------------------

    override suspend fun startServer(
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

    override suspend fun stopServer() {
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

    // ---- mDNS --------------------------------------------------------------------------------------

    override suspend fun advertise(advertisement: LanAdvertisement) {
        mutex.withLock {
            if (this.advertisement == advertisement) return@withLock
            this.advertisement = advertisement
            withContext(Dispatchers.IO) {
                refreshInstancesLocked()
                instances.forEach { (address, jmdns) -> registerLocked(address, jmdns) }
            }
            ensureRefreshLoopLocked()
        }
    }

    override suspend fun stopAdvertising() {
        mutex.withLock {
            advertisement = null
            withContext(Dispatchers.IO) {
                registered.forEach { (address, info) -> runCatching { instances[address]?.unregisterService(info) } }
                registered.clear()
                closeIdleLocked()
            }
        }
    }

    override suspend fun startBrowsing() {
        mutex.withLock {
            if (browsing) return@withLock
            browsing = true
            withContext(Dispatchers.IO) {
                refreshInstancesLocked()
                instances.forEach { (address, jmdns) -> jmdns.addServiceListener(LanTxt.SERVICE_TYPE, Browser(address)) }
            }
            ensureRefreshLoopLocked()
        }
    }

    override fun primaryAddress(): String? {
        val candidates = lanInterfaceAddresses()
        // UDP 套接字 connect 只选路由、不发包：得到默认路由所在网卡的地址。代理软件的 TUN 网卡等不在候选里时退回第一块局域网网卡。
        val routed =
            runCatching {
                DatagramSocket().use { socket ->
                    socket.connect(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)), 53)
                    socket.localAddress
                }
            }.getOrNull()
        return (candidates.firstOrNull { it == routed } ?: candidates.firstOrNull())?.hostAddress
    }

    /** 应用退出时调用：发 mDNS 告别包让别人尽快移除本机，最多等 [CLOSE_TIMEOUT_MILLIS]，不让退出卡住。 */
    override fun close() {
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) {
                stopServer()
                mutex.withLock {
                    refreshJob?.cancel()
                    instances.values.forEach { runCatching { it.close() } }
                    instances.clear()
                    registered.clear()
                }
            }
        }
        scope.cancel()
    }

    /** 按当前网卡增减 JmDNS 实例；新实例按需发布、浏览。调用方持有 [mutex] 并在 IO 线程上。 */
    private fun refreshInstancesLocked() {
        val wanted = lanInterfaceAddresses().toSet()
        (instances.keys - wanted).forEach { address ->
            log.i { "网卡 ${Redact.ip(address.hostAddress)} 已不可用，停止其上的局域网发现" }
            runCatching { instances.remove(address)?.close() }
            registered.remove(address)
            found.keys.removeAll { it.startsWith("${address.hostAddress}/") }
        }
        (wanted - instances.keys).forEach { address ->
            val jmdns =
                try {
                    JmDNS.create(address, "gorc-${address.hostAddress.replace('.', '-')}")
                } catch (e: Exception) {
                    log.w(e) { "无法在网卡 ${Redact.ip(address.hostAddress)} 上启动 mDNS" }
                    return@forEach
                }
            instances[address] = jmdns
            if (browsing) jmdns.addServiceListener(LanTxt.SERVICE_TYPE, Browser(address))
            if (advertisement != null) registerLocked(address, jmdns)
            log.i { "在网卡 ${Redact.ip(address.hostAddress)} 上启动 mDNS" }
        }
        publish()
    }

    private fun registerLocked(
        address: InetAddress,
        jmdns: JmDNS,
    ) {
        val current = advertisement ?: return
        registered.remove(address)?.let { runCatching { jmdns.unregisterService(it) } }
        val info = ServiceInfo.create(LanTxt.SERVICE_TYPE, current.name.ifBlank { "GoRC" }, current.port, 0, 0, LanTxt.encode(current))
        try {
            jmdns.registerService(info)
            registered[address] = info
        } catch (e: Exception) {
            log.w(e) { "无法在网卡 ${Redact.ip(address.hostAddress)} 上发布本机" }
        }
    }

    /** 既不发布也不浏览时关掉全部实例，不在网络上留任何监听。 */
    private fun closeIdleLocked() {
        if (advertisement != null || browsing) return
        refreshJob?.cancel()
        refreshJob = null
        instances.values.forEach { runCatching { it.close() } }
        instances.clear()
        found.clear()
        publish()
    }

    private fun ensureRefreshLoopLocked() {
        if (refreshJob?.isActive == true) return
        refreshJob =
            scope.launch {
                while (isActive) {
                    delay(INTERFACE_REFRESH_MILLIS)
                    mutex.withLock { refreshInstancesLocked() }
                }
            }
    }

    private fun publish() {
        mutableDevices.value =
            found.values
                .distinctBy { it.fingerprint }
                .sortedBy { it.name.lowercase() }
    }

    /** 一块网卡上的浏览回调（JmDNS 的线程）：新服务先请求解析，解析完成才有地址与 TXT。 */
    private inner class Browser(
        private val network: InetAddress,
    ) : ServiceListener {
        private fun key(name: String) = "${network.hostAddress}/$name"

        override fun serviceAdded(event: ServiceEvent) {
            event.dns.requestServiceInfo(event.type, event.name)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            if (found.remove(key(event.name)) != null) publish()
        }

        override fun serviceResolved(event: ServiceEvent) {
            val info = event.info ?: return
            val host = info.inet4Addresses.firstOrNull()?.hostAddress ?: return
            val txt = info.propertyNames.toList().associateWith { info.getPropertyString(it).orEmpty() }
            val device = LanTxt.decode(txt, host, info.port) ?: return
            found[key(event.name)] = device
            publish()
        }
    }

    private companion object {
        const val JMDNS_TTL_PROPERTY = "net.dns.ttl"
        const val JMDNS_TTL_SECONDS = 120
        const val PING_PERIOD_MILLIS = 15_000L
        const val MAX_LAN_FRAME_BYTES = 64L * 1024
        const val INTERFACE_REFRESH_MILLIS = 30_000L
        const val STOP_GRACE_MILLIS = 0L
        const val STOP_TIMEOUT_MILLIS = 1_000L
        const val CLOSE_TIMEOUT_MILLIS = 3_000L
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
 * 也不是常见的虚拟机、容器网卡；地址在私有网段（10/8、172.16/12、192.168/16）。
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

private val VIRTUAL_NAME_PREFIXES = listOf("docker", "veth", "vmnet", "vboxnet", "utun", "awdl", "llw", "bridge", "tun", "tap", "zt")
private val VIRTUAL_DISPLAY_NAMES =
    listOf("virtualbox", "vmware", "hyper-v", "vethernet", "wsl", "tap-windows", "zerotier", "tailscale", "wireguard", "loopback")

private fun NetworkInterface.looksVirtual(): Boolean {
    val lowerName = name.lowercase()
    val lowerDisplay = displayName.orEmpty().lowercase()
    return VIRTUAL_NAME_PREFIXES.any { lowerName.startsWith(it) } || VIRTUAL_DISPLAY_NAMES.any { it in lowerDisplay }
}
