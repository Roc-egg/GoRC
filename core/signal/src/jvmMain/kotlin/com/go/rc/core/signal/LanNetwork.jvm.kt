package com.go.rc.core.signal

import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import io.ktor.server.cio.CIO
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
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

actual fun platformLanNetwork(): LanNetwork? = JvmLanNetwork()

/**
 * 桌面（Windows、macOS）的局域网发现与直连信令（ADR-024，docs/02 §5.4）：
 * - [LanSignalServer] 承载 `/v1/lan`（与 Android 共用）；
 * - 发布本机用 JmDNS，浏览别的设备用 [MdnsBrowser]，都在每块局域网网卡上各开一个：只绑一块的话，有虚拟网卡、VPN 时容易选错；
 *   每 30 秒复查一次网卡。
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
    private val server = LanSignalServer()

    private val instances = mutableMapOf<InetAddress, JmDNS>()
    private val registered = mutableMapOf<InetAddress, ServiceInfo>()
    private var advertisement: LanAdvertisement? = null
    private val browsers = ConcurrentHashMap<InetAddress, MdnsBrowser>()
    private var browsing = false
    private var refreshJob: Job? = null

    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())
    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    // ---- 直连信令 ----------------------------------------------------------------------------------

    override suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? = server.start(preferredPort, onConnection)

    override suspend fun stopServer() = server.stop()

    // ---- mDNS --------------------------------------------------------------------------------------

    override suspend fun advertise(advertisement: LanAdvertisement) {
        mutex.withLock {
            if (this.advertisement == advertisement) return@withLock
            this.advertisement = advertisement
            withContext(Dispatchers.IO) {
                // 新开的实例会顺带发布；已有的实例换成新内容。
                val existing = instances.toMap()
                refreshInstancesLocked()
                existing.forEach { (address, jmdns) -> if (instances[address] === jmdns) registerLocked(address, jmdns) }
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
            withContext(Dispatchers.IO) { refreshInstancesLocked() }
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
                    browsers.values.forEach { it.close() }
                    browsers.clear()
                }
            }
        }
        scope.cancel()
    }

    /** 按当前网卡增减发布与浏览的实例，只开用得到的那种。调用方持有 [mutex] 并在 IO 线程上。 */
    private fun refreshInstancesLocked() {
        val addresses = lanInterfaceAddresses().toSet()
        val advertiseOn = if (advertisement != null) addresses else emptySet()
        (instances.keys - advertiseOn).forEach { address ->
            log.i { "停止在网卡 ${Redact.ip(address.hostAddress)} 上发布" }
            runCatching { instances.remove(address)?.close() }
            registered.remove(address)
        }
        (advertiseOn - instances.keys).forEach { address ->
            val jmdns =
                try {
                    JmDNS.create(address, "gorc-${address.hostAddress.replace('.', '-')}")
                } catch (e: Exception) {
                    log.w(e) { "无法在网卡 ${Redact.ip(address.hostAddress)} 上启动 mDNS" }
                    return@forEach
                }
            instances[address] = jmdns
            registerLocked(address, jmdns)
            log.i { "在网卡 ${Redact.ip(address.hostAddress)} 上启动 mDNS" }
        }
        val browseOn = if (browsing) addresses else emptySet()
        (browsers.keys - browseOn).forEach { browsers.remove(it)?.close() }
        (browseOn - browsers.keys).forEach { address ->
            try {
                val browser = MdnsBrowser(address, ::publish)
                browsers[address] = browser
                scope.launch { browser.run() }
                log.i { "在网卡 ${Redact.ip(address.hostAddress)} 上查找局域网设备" }
            } catch (e: IOException) {
                log.w(e) { "无法在网卡 ${Redact.ip(address.hostAddress)} 上查找局域网设备" }
            }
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

    /** 停止发布后关掉 JmDNS；也不浏览时不再复查网卡，不在网络上留任何监听。 */
    private fun closeIdleLocked() {
        instances.values.forEach { runCatching { it.close() } }
        instances.clear()
        if (browsing) return
        refreshJob?.cancel()
        refreshJob = null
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

    /** 同一设备经多块网卡被发现时按指纹去重。浏览线程与刷新都会调用。 */
    private fun publish() {
        val next =
            browsers.values
                .flatMap { it.devices }
                .distinctBy { it.fingerprint }
                .sortedBy { it.name.lowercase() }
        if (next.size != mutableDevices.value.size) log.i { "局域网里有 ${next.size} 台设备（含本机）" }
        mutableDevices.value = next
    }

    private companion object {
        const val JMDNS_TTL_PROPERTY = "net.dns.ttl"
        const val JMDNS_TTL_SECONDS = 120
        const val INTERFACE_REFRESH_MILLIS = 30_000L
        const val CLOSE_TIMEOUT_MILLIS = 3_000L
    }
}
