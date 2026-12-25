package com.go.rc.core.signal

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.go.rc.core.log.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.ArrayDeque

/**
 * Android 的局域网发现与直连信令（ADR-024、ADR-026）：用系统的 NsdManager 发布与浏览 `_gorc._tcp`（TXT 记录见 docs/03 §10），
 * 被控端由 [LanSignalServer] 监听 `/v1/lan`（与桌面共用）。出站直连由 [SignalTransport] 连 [LanAddress.endpoint]。
 *
 * NsdManager 用系统的 mDNS 守护进程，不需要组播锁；旧版本一次只能解析一个服务，这里排队逐个解析。
 * 回调在 NsdManager 的线程上，状态都在 [lock] 下读写。需要应用上下文，由宿主创建后经 AppEnvironment 交给共享代码。
 */
class AndroidLanNetwork(
    context: Context,
    /**
     * 等到用户答复局域网授权（Android 17 起，由宿主申请），返回是否允许。没有授权就调用 discoverServices，
     * 系统会改为弹出设备选择窗口，而且只放行选中的那台。
     */
    private val awaitAccess: suspend () -> Boolean = { true },
) : LanNetwork {
    private val log = Logger("lan")
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val lock = Any()
    private val found = mutableMapOf<String, LanDevice>()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var browsing = false
    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())

    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    private val server = LanSignalServer()

    /** 正在发布的内容与它的系统监听器；NsdManager 不能更新已发布的服务，内容变化时先撤下再发布。持 [lock] 访问。 */
    private var advertised: LanAdvertisement? = null
    private var registration: NsdManager.RegistrationListener? = null

    private val discovery =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) {
                log.w { "局域网发现启动失败（$errorCode）" }
                synchronized(lock) { browsing = false }
            }

            override fun onStopDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(lock) { pending.addLast(info) }
                resolveNext()
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(lock) {
                    if (found.remove(info.serviceName) != null) publish()
                }
            }
        }

    override suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? {
        // Android 17 起没有局域网权限时收不到局域网的连接；用户允许后才监听。
        if (!awaitAccess()) return null
        return server.start(preferredPort, onConnection)
    }

    override suspend fun stopServer() = server.stop()

    override suspend fun advertise(advertisement: LanAdvertisement) {
        val info =
            NsdServiceInfo().apply {
                serviceName = advertisement.name.ifBlank { "GoRC" }
                serviceType = SERVICE_TYPE
                port = advertisement.port
                LanTxt.encode(advertisement).forEach { (key, value) -> setAttribute(key, value) }
            }
        val listener = Registration()
        synchronized(lock) {
            if (advertised == advertisement) return
            unregisterLocked()
            advertised = advertisement
            registration = listener
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: IllegalArgumentException) {
            log.w(e) { "无法在局域网发布本机" }
            synchronized(lock) { if (registration === listener) forgetLocked() }
        }
    }

    override suspend fun stopAdvertising() {
        synchronized(lock) { unregisterLocked() }
    }

    private fun unregisterLocked() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        forgetLocked()
    }

    private fun forgetLocked() {
        registration = null
        advertised = null
    }

    private inner class Registration : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = log.i { "已在局域网发布本机" }

        override fun onRegistrationFailed(
            info: NsdServiceInfo,
            errorCode: Int,
        ) {
            log.w { "在局域网发布本机失败（$errorCode）" }
            synchronized(lock) { if (registration === this) forgetLocked() }
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

        override fun onUnregistrationFailed(
            info: NsdServiceInfo,
            errorCode: Int,
        ) = Unit
    }

    override suspend fun startBrowsing() {
        if (!awaitAccess()) {
            log.w { "没有局域网访问权限，不浏览局域网设备" }
            return
        }
        synchronized(lock) {
            if (browsing) return
            browsing = true
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
    }

    /** 首页显示给对方输入的地址：Wi-Fi 优先；没有时用热点、有线等其余局域网网卡。 */
    override fun primaryAddress(): String? {
        val addresses = lanInterfaceAddresses()
        val wifi = addresses.firstOrNull { NetworkInterface.getByInetAddress(it)?.name?.startsWith("wlan") == true }
        return (wifi ?: addresses.firstOrNull())?.hostAddress
    }

    override fun close() {
        val wasBrowsing =
            synchronized(lock) {
                val was = browsing
                browsing = false
                was
            }
        if (wasBrowsing) runCatching { nsd.stopServiceDiscovery(discovery) }
        synchronized(lock) { unregisterLocked() }
        runBlocking { withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { server.stop() } }
    }

    /** 逐个解析发现的服务：旧版本的 NsdManager 同时只能解析一个，并发会直接失败。 */
    private fun resolveNext() {
        val next =
            synchronized(lock) {
                if (resolving) return
                val info = pending.pollFirst() ?: return
                resolving = true
                info
            }
        @Suppress("DEPRECATION") // registerServiceInfoCallback 要 Android 14；resolveService 在各版本都可用。
        nsd.resolveService(
            next,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(
                    info: NsdServiceInfo,
                    errorCode: Int,
                ) = finish()

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = reachableAddress(info)
                    val txt = info.attributes.mapValues { (_, value) -> value?.decodeToString().orEmpty() }
                    val device = host?.let { LanTxt.decode(txt, it, info.port) }
                    synchronized(lock) {
                        if (device != null) {
                            found[info.serviceName] = device
                            publish()
                        }
                    }
                    finish()
                }
            },
        )
    }

    /** Android 14 起能拿到对方报出的全部地址，更早的版本只有系统挑的一个。 */
    private fun reachableAddress(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            return info.host?.hostAddress
        }
        val addresses = info.hostAddresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        return preferSameSubnet(addresses, lanInterfaceAddresses().mapNotNull { it.hostAddress })
    }

    private fun finish() {
        synchronized(lock) { resolving = false }
        resolveNext()
    }

    /** 调用方持有 [lock]。 */
    private fun publish() {
        mutableDevices.value = found.values.sortedBy { it.name }
    }

    private companion object {
        // NsdManager 的服务类型不带 “.local.”。
        const val SERVICE_TYPE = "_gorc._tcp"

        /** 退出时等监听停下的时限，不让界面销毁卡住。 */
        const val CLOSE_TIMEOUT_MILLIS = 1_500L
    }
}
