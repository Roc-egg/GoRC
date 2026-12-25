package com.go.rc.core.signal

import com.go.rc.core.log.Logger
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.darwin.NSObject
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs

// iOS 主控端的局域网发现（B8，ADR-024）：Info.plist 已声明 NSBonjourServices 与本地网络用途，第一次浏览时系统弹出本地网络授权。
actual fun platformLanNetwork(): LanNetwork? = IosLanNetwork(listen = false)

/** 能共享屏幕的 iOS 进程用的（主应用与广播扩展，ADR-032）：除了发布与浏览，还监听 `/v1/lan`。 */
fun listeningLanNetwork(): LanNetwork = IosLanNetwork(listen = true)

/**
 * 用 NSNetServiceBrowser 浏览 `_gorc._tcp` 并逐个解析出 IPv4 地址与 TXT 记录（docs/03 §10）。[listen] 为 false
 * （不能共享屏幕）时只用 NSNetService 发布一条“不能被连接”的记录，让别人的列表里看得到本机（ADR-030）。NSNetService 已标为过时，但它能直接给出地址与 TXT；NWBrowser 还得自己再建连接
 * 才能拿到地址。浏览与回调都在主线程（主运行循环）上。
 */
@OptIn(ExperimentalForeignApi::class)
private class IosLanNetwork(
    listen: Boolean,
) : LanNetwork {
    private val server = if (listen) LanSignalServer() else null
    private val log = Logger("lan")
    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())
    private var browser: NSNetServiceBrowser? = null
    private val delegate = BrowserDelegate(::onResolved, ::onRemoved)
    private val found = mutableMapOf<String, LanDevice>()

    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    override val canListen: Boolean = listen

    override suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? = server?.start(preferredPort, onConnection)

    override suspend fun stopServer() {
        server?.stop()
    }

    private var advertisement: LanAdvertisement? = null
    private var published: NSNetService? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        // 应用挂起后系统会收回发布与监听，回到前台时都重来一遍。
        NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            publish()
            scope.launch {
                val port = server?.restartIfIdle() ?: return@launch
                // 原来的端口被别的应用占了时换了端口，发布的记录要跟着改。
                val current = advertisement ?: return@launch
                if (port != current.port) advertise(current.copy(port = port))
            }
        }
    }

    override suspend fun advertise(advertisement: LanAdvertisement) {
        withContext(Dispatchers.Main) {
            this@IosLanNetwork.advertisement = advertisement
            publish()
        }
    }

    override suspend fun stopAdvertising() {
        withContext(Dispatchers.Main) {
            advertisement = null
            publish()
        }
    }

    /** 主线程调用。 */
    private fun publish() {
        published?.stop()
        published = null
        val current = advertisement ?: return
        val txt = LanTxt.encode(current).entries.associate { (key, value) -> (key as Any?) to value.encodeToByteArray().toNSData() }
        val service = NSNetService(domain = "local.", type = SERVICE_TYPE, name = current.name.ifBlank { "GoRC" }, port = current.port)
        service.setTXTRecordData(NSNetService.dataFromTXTRecordDictionary(txt))
        service.publish()
        published = service
    }

    private fun ByteArray.toNSData(): NSData =
        if (isEmpty()) NSData() else usePinned { NSData.create(bytes = it.addressOf(0), length = size.convert()) }

    override suspend fun startBrowsing() {
        withContext(Dispatchers.Main) {
            if (browser != null) return@withContext
            val next = NSNetServiceBrowser()
            next.delegate = delegate
            next.searchForServicesOfType(SERVICE_TYPE, inDomain = "local.")
            browser = next
        }
    }

    override fun primaryAddress(): String? = localIpv4Addresses().firstOrNull()

    override fun close() {
        scope.cancel()
        CoroutineScope(Dispatchers.Default).launch { server?.stop() }
        browser?.stop()
        browser = null
        published?.stop()
        published = null
    }

    private fun onResolved(
        name: String,
        device: LanDevice?,
    ) {
        if (device == null) {
            log.d { "局域网设备的记录不完整，忽略" }
            return
        }
        found[name] = device
        mutableDevices.value = found.values.sortedBy { it.name }
    }

    private fun onRemoved(name: String) {
        if (found.remove(name) != null) mutableDevices.value = found.values.sortedBy { it.name }
    }

    private companion object {
        const val SERVICE_TYPE = "_gorc._tcp."
    }
}

/** NSNetServiceBrowser / NSNetService 的委托（Objective-C 的子类不能是内部类，回调经构造参数交回）。 */
@OptIn(ExperimentalForeignApi::class)
private class BrowserDelegate(
    private val onResolved: (String, LanDevice?) -> Unit,
    private val onRemoved: (String) -> Unit,
) : NSObject(),
    NSNetServiceBrowserDelegateProtocol,
    NSNetServiceDelegateProtocol {
    /** 解析中的服务要留着引用，否则解析完成前就被释放。 */
    private val resolving = mutableMapOf<String, NSNetService>()

    @ObjCSignatureOverride
    override fun netServiceBrowser(
        browser: NSNetServiceBrowser,
        didFindService: NSNetService,
        moreComing: Boolean,
    ) {
        resolving[didFindService.name] = didFindService
        didFindService.delegate = this
        didFindService.resolveWithTimeout(RESOLVE_TIMEOUT_SECONDS)
    }

    @ObjCSignatureOverride
    override fun netServiceBrowser(
        browser: NSNetServiceBrowser,
        didRemoveService: NSNetService,
        moreComing: Boolean,
    ) {
        resolving.remove(didRemoveService.name)
        onRemoved(didRemoveService.name)
    }

    override fun netServiceDidResolveAddress(sender: NSNetService) {
        resolving.remove(sender.name)
        val host = ipv4Of(sender) ?: sender.hostName?.removeSuffix(".") ?: return onResolved(sender.name, null)
        val txt =
            sender.TXTRecordData()?.let { data ->
                NSNetService.dictionaryFromTXTRecordData(data).entries.associate { (key, value) ->
                    key.toString() to ((value as? NSData)?.let { NSString.create(it, NSUTF8StringEncoding)?.toString() }.orEmpty())
                }
            } ?: emptyMap()
        onResolved(sender.name, LanTxt.decode(txt, host, sender.port.toInt()))
    }

    override fun netService(
        sender: NSNetService,
        didNotResolve: Map<Any?, *>,
    ) {
        resolving.remove(sender.name)
    }

    /** 对方的 IPv4 地址（sockaddr_in：sin_len、sin_family、sin_port、sin_addr）；只有 IPv6 时返回 null。 */
    private fun ipv4Of(service: NSNetService): String? {
        val addresses =
            service.addresses.orEmpty().mapNotNull { item ->
                val data = item as? NSData ?: return@mapNotNull null
                val bytes = data.bytes?.reinterpret<UByteVar>() ?: return@mapNotNull null
                if (data.length < 8u || bytes[1].toInt() != AF_INET) return@mapNotNull null
                "${bytes[4]}.${bytes[5]}.${bytes[6]}.${bytes[7]}"
            }
        return preferSameSubnet(addresses, localIpv4Addresses())
    }
}

// Objective-C 子类的伴生对象不能有字段，常量放在文件级。
private const val RESOLVE_TIMEOUT_SECONDS = 5.0
private const val AF_INET = 2

/** 本机 Wi-Fi、有线与个人热点的 IPv4 地址，Wi-Fi（en0）在前；蜂窝与 VPN 的地址局域网里的人连不上，不算。 */
@OptIn(ExperimentalForeignApi::class)
private fun localIpv4Addresses(): List<String> =
    memScoped {
        val head = alloc<CPointerVar<ifaddrs>>()
        if (getifaddrs(head.ptr) != 0) return emptyList()
        val found = mutableListOf<Pair<String, String>>()
        var next = head.value
        while (next != null) {
            val item = next.pointed
            val name = item.ifa_name?.toKString().orEmpty()
            val bytes = item.ifa_addr?.reinterpret<UByteVar>()
            if (bytes != null && bytes[1].toInt() == AF_INET && (name.startsWith("en") || name.startsWith("bridge"))) {
                found += name to "${bytes[4]}.${bytes[5]}.${bytes[6]}.${bytes[7]}"
            }
            next = item.ifa_next
        }
        freeifaddrs(head.value)
        found.filter { SignalUrl.isLocalHost(it.second) }.sortedBy { it.first }.map { it.second }
    }
