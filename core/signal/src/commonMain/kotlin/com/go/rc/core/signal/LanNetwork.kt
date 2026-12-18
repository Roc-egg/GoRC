package com.go.rc.core.signal

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import kotlinx.coroutines.flow.StateFlow

/**
 * 局域网直连的地址 `host[:port]`（docs/03 §10）：只接受不出局域网的主机——私有网段、回环、链路本地的 IPv4 字面量，
 * 以及 `localhost` / `*.local`（与明文 `ws://` 信令的规则相同，[SignalUrl]）。V1 不支持 IPv6 字面量。
 */
data class LanAddress(
    val host: String,
    val port: Int = DEFAULT_PORT,
) {
    /** 显示与复制用：默认端口省略。 */
    override fun toString(): String = if (port == DEFAULT_PORT) host else "$host:$port"

    /** 直连信令的 WebSocket 地址。 */
    val endpoint: String get() = "ws://$host:$port$PATH"

    companion object {
        const val DEFAULT_PORT = 21900
        const val PATH = "/v1/lan"

        /** 解析 `192.168.1.20`、`192.168.1.20:21900`、`mac-mini.local`；不是局域网地址时返回 null。 */
        fun parse(text: String): LanAddress? {
            val trimmed = text.trim().lowercase()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it == '/' || it == '[' }) return null
            val parts = trimmed.split(':')
            val port =
                when (parts.size) {
                    1 -> DEFAULT_PORT
                    2 -> parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    else -> return null
                }
            val host = parts[0]
            if (!SignalUrl.isLocalHost(host)) return null
            return LanAddress(host, port)
        }
    }
}

/** 被控端在局域网里发布的本机信息（mDNS TXT，docs/03 §10）。 */
data class LanAdvertisement(
    val port: Int,
    val name: String,
    val platform: DevicePlatform,
    /** 身份公钥 SHA-256 的前 8 字节，16 位小写十六进制（[lanFingerprint]）。 */
    val fingerprint: String,
    val deviceId: DeviceId?,
)

/** 局域网里发现的一台设备。名称、平台、设备码都是对方自报，未经认证，只用于显示与匹配。 */
data class LanDevice(
    val name: String,
    val platform: DevicePlatform?,
    val deviceId: DeviceId?,
    val fingerprint: String,
    val address: LanAddress,
)

/** 身份指纹：身份公钥 SHA-256（由调用方经 CryptoProvider 计算）的前 8 字节，16 位小写十六进制。 */
fun lanFingerprint(publicKeySha256: ByteArray): String =
    publicKeySha256.take(LAN_FINGERPRINT_BYTES).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

private const val LAN_FINGERPRINT_BYTES = 8

/** mDNS 服务类型与 TXT 记录的编解码（docs/03 §10）。 */
object LanTxt {
    const val SERVICE_TYPE = "_gorc._tcp.local."

    /** TXT 里设备名的上限：单条 TXT 字符串最长 255 字节，中文按 3 字节算留足余量。 */
    private const val MAX_NAME_LENGTH = 60
    private val FINGERPRINT = Regex("^[0-9a-f]{16}$")

    fun encode(advertisement: LanAdvertisement): Map<String, String> =
        mapOf(
            "v" to "1",
            "id" to advertisement.deviceId?.toString().orEmpty(),
            "fp" to advertisement.fingerprint,
            "p" to platformName(advertisement.platform),
            "n" to advertisement.name.take(MAX_NAME_LENGTH),
        )

    /** 版本不对、指纹格式不对、地址不是局域网地址的记录返回 null；未知平台、无效设备码按缺省处理。 */
    fun decode(
        txt: Map<String, String>,
        host: String,
        port: Int,
    ): LanDevice? {
        if (txt["v"] != "1") return null
        val fingerprint = txt["fp"]?.takeIf { FINGERPRINT.matches(it) } ?: return null
        val address = LanAddress.parse("$host:$port") ?: return null
        return LanDevice(
            name = txt["n"].orEmpty().take(MAX_NAME_LENGTH),
            platform = txt["p"]?.let(::platformOf),
            deviceId = txt["id"]?.takeIf { it.isNotEmpty() }?.let(DeviceId::parse),
            fingerprint = fingerprint,
            address = address,
        )
    }

    // 平台用序列化名（与协议 JSON 一致，如 macos），不用枚举常量名。
    private fun platformName(platform: DevicePlatform): String = DevicePlatform.serializer().descriptor.getElementName(platform.ordinal)

    private fun platformOf(name: String): DevicePlatform? {
        val index = DevicePlatform.serializer().descriptor.getElementIndex(name)
        return DevicePlatform.entries.getOrNull(index)
    }
}

/** 被控端收到的一条直连信令连接：[remoteHost] 已通过来源地址与频率检查（日志里用 Redact.ip 打码）。 */
class LanInbound(
    val remoteHost: String,
    val remotePort: Int,
    val connection: SignalConnection,
)

/**
 * 局域网发现与直连信令的平台实现（docs/02 §5.4、ADR-024）：被控端监听 `/v1/lan` 并经 mDNS 发布本机，主控端浏览设备。
 * 出站连接不在这里：主控端用 [SignalTransport] 连 [LanAddress.endpoint]。
 */
interface LanNetwork {
    /** 能否监听直连信令、发布本机（被控端）；移动端主控只浏览，为 false。 */
    val canListen: Boolean get() = true

    /**
     * 开始监听：先试 [preferredPort]，被占用时由系统分配。返回实际端口；已在监听时返回当前端口；失败返回 null。
     * [onConnection] 在连接存续期间挂起，返回即关闭连接；只会收到来自局域网地址、未超频率限制的连接。
     */
    suspend fun startServer(
        preferredPort: Int,
        onConnection: suspend (LanInbound) -> Unit,
    ): Int?

    suspend fun stopServer()

    /** 发布本机；内容变化时再次调用即更新。 */
    suspend fun advertise(advertisement: LanAdvertisement)

    suspend fun stopAdvertising()

    /** 浏览到的设备（可能包含本机，调用方按指纹排除）；[startBrowsing] 之后持续更新。 */
    val devices: StateFlow<List<LanDevice>>

    suspend fun startBrowsing()

    /** 本机首选的局域网 IPv4 地址（默认路由所在网卡），没有时为 null。 */
    fun primaryAddress(): String?

    /** 停止一切（应用退出时）。 */
    fun close()
}

/** 当前平台的实现；还不支持局域网直连的平台（桌面以外，ADR-024）返回 null。 */
expect fun platformLanNetwork(): LanNetwork?
