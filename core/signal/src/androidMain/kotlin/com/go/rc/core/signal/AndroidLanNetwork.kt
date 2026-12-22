package com.go.rc.core.signal

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.go.rc.core.log.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

/**
 * Android 主控端的局域网发现（B8，ADR-024）：用系统的 NsdManager 浏览 `_gorc._tcp`，解析 TXT 记录（docs/03 §10）。
 * 只浏览不发布、不监听：Android 被控在 B9。出站直连仍由 [SignalTransport] 连 [LanAddress.endpoint]。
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

    override val canListen: Boolean = false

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
    ): Int? = null

    override suspend fun stopServer() = Unit

    override suspend fun advertise(advertisement: LanAdvertisement) = Unit

    override suspend fun stopAdvertising() = Unit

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

    /** 主控端不监听，不需要本机地址（首页的“局域网地址”只在被控端显示）。 */
    override fun primaryAddress(): String? = null

    override fun close() {
        val wasBrowsing =
            synchronized(lock) {
                val was = browsing
                browsing = false
                was
            }
        if (wasBrowsing) runCatching { nsd.stopServiceDiscovery(discovery) }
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
                    @Suppress("DEPRECATION")
                    val host = info.host?.hostAddress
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
    }
}
