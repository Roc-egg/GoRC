package com.go.rc.core.signal

import com.go.rc.core.log.Logger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.darwin.NSObject

// iOS 主控端的局域网发现（B8，ADR-024）：Info.plist 已声明 NSBonjourServices 与本地网络用途，第一次浏览时系统弹出本地网络授权。
actual fun platformLanNetwork(): LanNetwork? = IosLanNetwork()

/**
 * 用 NSNetServiceBrowser 浏览 `_gorc._tcp` 并逐个解析出 IPv4 地址与 TXT 记录（docs/03 §10）。只浏览不发布、不监听
 * （iOS 被控在 B9 用广播扩展，不走这里）。NSNetService 已标为过时，但它能直接给出地址与 TXT；NWBrowser 还得自己再建连接
 * 才能拿到地址。浏览与回调都在主线程（主运行循环）上。
 */
@OptIn(ExperimentalForeignApi::class)
private class IosLanNetwork : LanNetwork {
    private val log = Logger("lan")
    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())
    private var browser: NSNetServiceBrowser? = null
    private val delegate = BrowserDelegate(::onResolved, ::onRemoved)
    private val found = mutableMapOf<String, LanDevice>()

    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    override val canListen: Boolean = false

    override suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? = null

    override suspend fun stopServer() = Unit

    override suspend fun advertise(advertisement: LanAdvertisement) = Unit

    override suspend fun stopAdvertising() = Unit

    override suspend fun startBrowsing() {
        withContext(Dispatchers.Main) {
            if (browser != null) return@withContext
            val next = NSNetServiceBrowser()
            next.delegate = delegate
            next.searchForServicesOfType(SERVICE_TYPE, inDomain = "local.")
            browser = next
        }
    }

    override fun primaryAddress(): String? = null

    override fun close() {
        browser?.stop()
        browser = null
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

    /** 第一个 IPv4 地址（sockaddr_in：sin_len、sin_family、sin_port、sin_addr）；只有 IPv6 时返回 null。 */
    private fun ipv4Of(service: NSNetService): String? {
        for (item in service.addresses.orEmpty()) {
            val data = item as? NSData ?: continue
            val bytes = data.bytes?.reinterpret<UByteVar>() ?: continue
            if (data.length < 8u || bytes[1].toInt() != AF_INET) continue
            return "${bytes[4]}.${bytes[5]}.${bytes[6]}.${bytes[7]}"
        }
        return null
    }
}

// Objective-C 子类的伴生对象不能有字段，常量放在文件级。
private const val RESOLVE_TIMEOUT_SECONDS = 5.0
private const val AF_INET = 2
