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
import com.go.rc.core.signal.LanAdvertisement
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.LanInbound
import com.go.rc.core.signal.LanNetwork
import com.go.rc.core.signal.LanTxt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.ArkTS.ArkTS_Napi_NativeModule.napi_value

/**
 * harmonyApp 的 `PlatformBridge.ets`（docs/02 §3.3）：只有 ArkTS 接口的系统能力——mDNS 浏览、写剪贴板、设备名与刷新率。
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
 * 所以只把对方复制的文本写进本机；本机的文本用软键盘自带的粘贴输入给对方。
 */
internal class OhosClipboard(
    private val bridge: OhosPlatformBridge,
) : ClipboardAccess {
    override val canRead: Boolean = false

    override fun readText(): String? = null

    override fun writeText(text: String) {
        bridge.post { call("writeClipboard", text.nApiValue()) }
    }
}

/**
 * 鸿蒙主控端的局域网发现（B8，ADR-024）：系统 mDNS（ArkTS 的 `@ohos.net.mdns`）浏览 `_gorc._tcp`，ArkTS 解析出地址、端口
 * 与 TXT 后以 JSON 交回，这里按 [LanTxt] 校验。只浏览不发布、不监听（鸿蒙被控在 V1.0 之后，ADR-021）。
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
    override fun primaryAddress(): String? = null

    override fun close() {
        bridge.post {
            call("stopLanBrowsing")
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
