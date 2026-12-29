package com.go.rc

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.IceServerConfig

/** 设置里“中继服务器（TURN）”的地址能不能用（docs/01 §8.5）。 */
internal sealed interface RelayAddress {
    /** 没有填：用信令服务器下发的。 */
    data object None : RelayAddress

    data object Malformed : RelayAddress

    /** 写得对，但这个平台用不了：原生端的 ICE 库只支持 UDP 中继（docs/02 §5.2），TCP 与 TLS 只有浏览器能用。 */
    data object Unsupported : RelayAddress

    /** [url] 为 W3C RTCIceServer 的写法，例如 `turn:relay.example.com:3478`。 */
    data class Valid(
        val url: String,
    ) : RelayAddress
}

/** 用户常常只填主机名和端口，没有写 `turn:` 的按它补上。 */
internal fun parseRelayAddress(
    text: String,
    platform: DevicePlatform,
): RelayAddress {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return RelayAddress.None
    val match = RelayPattern.matchEntire(trimmed) ?: return RelayAddress.Malformed
    val scheme = match.groupValues[1].lowercase().ifEmpty { "turn" }
    val host = match.groupValues[2]
    val port = match.groupValues[3]
    val transport = match.groupValues[4].lowercase()
    if (port.isNotEmpty() && port.toInt() !in 1..65535) return RelayAddress.Malformed
    if ((scheme == "turns" || transport == "tcp") && platform != DevicePlatform.WEB) return RelayAddress.Unsupported
    return RelayAddress.Valid(
        buildString {
            append(scheme).append(':').append(host)
            if (port.isNotEmpty()) append(':').append(port)
            if (transport.isNotEmpty()) append("?transport=").append(transport)
        },
    )
}

/** `[turn:|turns:]主机[:端口][?transport=udp|tcp]`；主机为域名、IPv4 或方括号里的 IPv6。 */
private val RelayPattern =
    Regex(
        """(?:(turns?):)?([a-z0-9](?:[a-z0-9.-]*[a-z0-9])?|\[[0-9a-f:.]+])(?::([0-9]{1,5}))?(?:\?transport=(udp|tcp))?""",
        RegexOption.IGNORE_CASE,
    )

/** 用户自己的中继；没有填、填得不对或打开了“仅局域网”时为 null。 */
internal fun AppSettings.ownRelay(platform: DevicePlatform): IceServerConfig? {
    if (lanOnly) return null
    val address = parseRelayAddress(relayServer, platform) as? RelayAddress.Valid ?: return null
    return IceServerConfig(
        urls = listOf(address.url),
        username = relayUsername.ifEmpty { null },
        credential = relayCredential.ifEmpty { null },
    )
}

internal val String.isRelayUrl: Boolean get() = startsWith("turn", ignoreCase = true)

/** 填了自己的中继就只用它，不再用服务器下发的：用户填它往往就是为了让流量走自己的机器。STUN 不受影响。 */
internal fun List<IceServerConfig>.withOwnRelay(own: IceServerConfig?): List<IceServerConfig> {
    if (own == null) return this
    val others =
        mapNotNull { server ->
            server.urls
                .filterNot { it.isRelayUrl }
                .takeIf { it.isNotEmpty() }
                ?.let { server.copy(urls = it) }
        }
    return others + own
}
