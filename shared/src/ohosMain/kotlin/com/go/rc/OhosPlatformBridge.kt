@file:OptIn(ExperimentalForeignApi::class)

package com.go.rc

import androidx.compose.ui.napi.JsFunction
import androidx.compose.ui.napi.JsObject
import androidx.compose.ui.napi.asInt
import androidx.compose.ui.napi.asString
import androidx.compose.ui.napi.jsFunction
import androidx.compose.ui.napi.nApiValue
import com.go.rc.core.log.Logger
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.session.link.ClipboardContent
import com.go.rc.core.signal.LanAdvertisement
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.LanInbound
import com.go.rc.core.signal.LanNetwork
import com.go.rc.core.signal.LanSignalServer
import com.go.rc.core.signal.LanTxt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.ArkTS.ArkTS_Napi_NativeModule.napi_value

/**
 * harmonyApp 的 `PlatformBridge.ets`（docs/02 §3.3）：只有 ArkTS 接口的系统能力——mDNS、写剪贴板、设备名、刷新率、
 * 状态栏颜色与共享屏幕时的长时任务。
 * napi 只能在 ArkTS 主线程（也是 Compose 与 Dispatchers.Main 的线程）上调用：[call] 要求调用方已在主线程，
 * 别的线程经 [post] 转过去。
 */
internal class OhosPlatformBridge(
    bridge: napi_value,
) {
    // JsObject 持有 napi 引用，桥对象随应用一直存活。
    private val target = JsObject(bridge)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 设备型号名；取不到时为 null（改用平台名）。只在主线程调用。 */
    fun deviceName(): String? =
        target
            .call("deviceName")
            .asString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** 默认屏幕刷新率（Hz）；取不到时为 null。只在主线程调用。 */
    fun displayRefreshRate(): Int? = target.call("displayRefreshRate").asInt()?.takeIf { it > 0 }

    /** 本机的局域网 IPv4 地址；不在局域网里时为 null。只在主线程调用。 */
    fun lanAddress(): String? = target.call("lanAddress").asString()?.takeIf { it.isNotEmpty() }

    /** 用户允许过的“下载”里的应用文件夹；还没有允许时为 null。只在主线程调用。 */
    fun downloadFolder(): String? = target.call("downloadFolder").asString()?.takeIf { it.isNotEmpty() }

    /** 状态栏与导航条的图标改用适合深色（或浅色）界面的颜色。 */
    fun setSystemBarDark(dark: Boolean) = post { call("setSystemBarContent", (if (dark) "#FFFFFF" else "#000000").nApiValue()) }

    fun call(
        name: String,
        vararg args: napi_value?,
    ) {
        target.call(name, *args)
    }

    /** 从任意线程把 napi 调用排到主线程。 */
    fun post(block: OhosPlatformBridge.() -> Unit) {
        scope.launch { block() }
    }
}

/**
 * 鸿蒙主控端的剪贴板（docs/03 §9.4）：只写。读剪贴板要受限权限 READ_PASTEBOARD 或用户点系统的“粘贴”安全控件，
 * 所以只把对方复制的内容写进本机；本机的文本用软键盘自带的粘贴输入给对方。
 * 图片先写进缓存文件夹，由 ArkTS 解码后放进剪贴板，再删掉文件。
 */
internal class OhosClipboard(
    private val bridge: OhosPlatformBridge,
    cacheDirectory: String,
) : ClipboardAccess {
    private val image = Path(cacheDirectory, "clipboard-image")

    override val canRead: Boolean = false

    override val acceptsImages: Boolean = true

    override fun readText(): String? = null

    override fun writeText(text: String) {
        bridge.post { call("writeClipboard", text.nApiValue()) }
    }

    override fun write(content: ClipboardContent): Boolean {
        when (content) {
            // 只有桌面系统之间才复制粘贴文件（ADR-044）。
            is ClipboardContent.Files -> {
                return false
            }

            is ClipboardContent.Text -> {
                writeText(content.text)
            }

            is ClipboardContent.Image -> {
                try {
                    SystemFileSystem.sink(image).buffered().use { it.write(content.bytes) }
                } catch (_: IOException) {
                    return false
                }
                bridge.post { call("writeClipboardImage", image.toString().nApiValue()) }
            }
        }
        return true
    }
}

/**
 * 鸿蒙的局域网发现与直连（ADR-024、ADR-031）：系统 mDNS（ArkTS 的 `@ohos.net.mdns`）浏览 `_gorc._tcp`，ArkTS 解析出地址、端口
 * 与 TXT 后以 JSON 交回，这里按 [LanTxt] 校验。被控时由 [LanSignalServer] 监听 `/v1/lan`（与桌面、Android 共用），发布也用
 * 系统 mDNS。
 * 设备表只在主线程上读写。
 */
internal class OhosLanNetwork(
    private val bridge: OhosPlatformBridge,
) : LanNetwork {
    private val log = Logger("lan")
    private val found = mutableMapOf<String, LanDevice>()
    private val mutableDevices = MutableStateFlow<List<LanDevice>>(emptyList())
    private var onFound: JsFunction<*, *>? = null
    private var onLost: JsFunction<*, *>? = null

    override val devices: StateFlow<List<LanDevice>> = mutableDevices.asStateFlow()

    private val server = LanSignalServer()

    /** 地址只能在主线程上问系统，由 [advertise] 起的协程定时更新。 */
    private val address = MutableStateFlow<String?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var addressRefresh: Job? = null

    override suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int? {
        val port = server.start(preferredPort, onConnection) ?: return null
        withContext(Dispatchers.Main) {
            address.value = bridge.lanAddress()
            addressRefresh?.cancel()
            addressRefresh =
                scope.launch {
                    while (isActive) {
                        delay(ADDRESS_REFRESH_MILLIS)
                        address.value = bridge.lanAddress()
                    }
                }
        }
        return port
    }

    override suspend fun stopServer() {
        withContext(Dispatchers.Main) {
            addressRefresh?.cancel()
            addressRefresh = null
            address.value = null
        }
        server.stop()
    }

    override suspend fun advertise(advertisement: LanAdvertisement) {
        val txt = JsonObject(LanTxt.encode(advertisement).mapValues { (_, value) -> JsonPrimitive(value) }).toString()
        val name = advertisement.name.ifBlank { "GoRC" }
        bridge.post { call("startLanAdvertising", name.nApiValue(), advertisement.port.toString().nApiValue(), txt.nApiValue()) }
    }

    override suspend fun stopAdvertising() = bridge.post { call("stopLanAdvertising") }

    override suspend fun startBrowsing() {
        withContext(Dispatchers.Main) {
            if (onFound != null) return@withContext
            // 回调交给 ArkTS 的是 napi 函数；JsFunction 要一直留着，停止浏览时再释放。
            val found = jsFunction<Any, String, Unit> { json -> json?.let(::onServiceFound) }
            val lost = jsFunction<Any, String, Unit> { name -> name?.let(::onServiceLost) }
            onFound = found
            onLost = lost
            bridge.call("startLanBrowsing", found.jsValue, lost.jsValue)
        }
    }

    /** 主控端不监听，不需要本机地址。 */
    override fun primaryAddress(): String? = address.value

    override fun close() {
        // 停止监听要挂起，放到不随本对象取消的协程里做完。
        CoroutineScope(Dispatchers.Default).launch { server.stop() }
        bridge.post {
            addressRefresh?.cancel()
            call("stopLanBrowsing")
            call("stopLanAdvertising")
            onFound?.dispose()
            onLost?.dispose()
            onFound = null
            onLost = null
        }
    }

    private fun onServiceFound(json: String) {
        val device =
            try {
                val record = Json.parseToJsonElement(json).jsonObject
                val name = record["name"]?.jsonPrimitive?.contentOrNull ?: return
                val host = record["host"]?.jsonPrimitive?.contentOrNull ?: return
                val port = record["port"]?.jsonPrimitive?.intOrNull ?: return
                val txt = record["txt"]?.jsonObject?.mapValues { (_, value) -> value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
                LanTxt.decode(txt, host, port)?.let { name to it }
            } catch (e: IllegalArgumentException) {
                log.w { "局域网服务记录无法解析" }
                null
            } ?: return
        found[device.first] = device.second
        publish()
    }

    private fun onServiceLost(name: String) {
        if (found.remove(name) != null) publish()
    }

    private fun publish() {
        mutableDevices.value = found.values.sortedBy { it.name }
    }
}

private const val ADDRESS_REFRESH_MILLIS = 5_000L
