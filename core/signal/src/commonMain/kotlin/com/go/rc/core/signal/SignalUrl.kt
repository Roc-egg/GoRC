package com.go.rc.core.signal

/**
 * 信令服务器地址（docs/03 §5.1）。设置里填服务器根地址，例如 `wss://signal.example.com`，
 * 客户端在路径后拼 `/v1/signal`（已以它结尾则不重复）。
 *
 * - `wss://` 任何主机都允许。
 * - `ws://` 只允许回环、私有网段（10/8、172.16/12、192.168/16、100.64/10）、链路本地、IPv6 唯一本地地址与 `.local` 主机：
 *   方便局域网自建与调试；明文信令会暴露设备码与公钥，不能用于公网。
 */
class SignalUrl private constructor(
    /** 实际连接的 WebSocket 地址，主机名已转小写。 */
    val endpoint: String,
    /**
     * 认证签名里使用的主机名：URL 中的主机部分，小写、不带端口；IPv6 字面量去掉方括号，如 `fe80::1`。
     * 服务端用同样的规则从 WebSocket 请求的 Host 头取主机名验签（docs/03 §5.1），两边不一致会导致认证失败。
     */
    val host: String,
    val secure: Boolean,
) {
    /** 同一服务器的稳定标识（协议 + 主机 + 端口 + 路径），用于按服务器记住分配到的设备码。 */
    val serverKey: String get() = endpoint

    override fun toString(): String = "SignalUrl(secure=$secure)"

    override fun equals(other: Any?): Boolean = other is SignalUrl && other.endpoint == endpoint

    override fun hashCode(): Int = endpoint.hashCode()

    companion object {
        const val SIGNAL_PATH = "/v1/signal"

        /** 解析并校验设置中的地址；不合法时返回失败原因，界面据此提示用户。 */
        fun parse(text: String): SignalUrlResult {
            val trimmed = text.trim()
            val separator = trimmed.indexOf("://")
            if (separator <= 0) return SignalUrlResult.Invalid(SignalUrlError.MALFORMED)
            val scheme = trimmed.substring(0, separator).lowercase()
            if (scheme != "ws" && scheme != "wss") return SignalUrlResult.Invalid(SignalUrlError.UNSUPPORTED_SCHEME)
            val rest = trimmed.substring(separator + 3)
            if (rest.any { it == '?' || it == '#' || it == '@' || it.isWhitespace() }) {
                return SignalUrlResult.Invalid(SignalUrlError.MALFORMED)
            }
            val slash = rest.indexOf('/')
            val authority = (if (slash < 0) rest else rest.substring(0, slash)).lowercase()
            val path = if (slash < 0) "" else rest.substring(slash)
            val (host, port) = splitAuthority(authority) ?: return SignalUrlResult.Invalid(SignalUrlError.MALFORMED)
            if (scheme == "ws" && !isLocalHost(host)) return SignalUrlResult.Invalid(SignalUrlError.INSECURE_PUBLIC_HOST)
            val endpoint =
                buildString {
                    append(scheme).append("://").append(host)
                    if (port != null) append(':').append(port)
                    append(signalPath(path))
                }
            // 签名主机名去掉 IPv6 的方括号，与服务端从 Host 头取到的形式一致（docs/03 §5.1）。
            return SignalUrlResult.Valid(SignalUrl(endpoint, host.removePrefix("[").removeSuffix("]"), secure = scheme == "wss"))
        }

        private fun signalPath(path: String): String {
            val base = path.trimEnd('/')
            return if (base.endsWith(SIGNAL_PATH)) base else base + SIGNAL_PATH
        }

        /** 拆出主机与端口；主机只允许域名字符、IPv4 或方括号包住的 IPv6。 */
        private fun splitAuthority(authority: String): Pair<String, Int?>? {
            if (authority.isEmpty()) return null
            val host: String
            val portText: String?
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                host = authority.substring(0, close + 1)
                val tail = authority.substring(close + 1)
                portText =
                    when {
                        tail.isEmpty() -> null
                        tail.startsWith(':') -> tail.substring(1)
                        else -> return null
                    }
                val inner = host.substring(1, host.length - 1)
                if (inner.isEmpty() || !inner.all { it.isHexDigitOrColon() }) return null
            } else {
                val colon = authority.lastIndexOf(':')
                host = if (colon < 0) authority else authority.substring(0, colon)
                portText = if (colon < 0) null else authority.substring(colon + 1)
                if (host.isEmpty() || !host.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) return null
            }
            val port =
                portText?.let { text ->
                    val value = text.toIntOrNull()
                    if (text.isEmpty() || value == null || value !in 1..65535) return null
                    value
                }
            return host to port
        }

        private fun Char.isHexDigitOrColon(): Boolean = this in '0'..'9' || this in 'a'..'f' || this == ':' || this == '.'

        /** 明文 ws:// 允许的主机：不出局域网的地址。 */
        internal fun isLocalHost(host: String): Boolean {
            if (host == "localhost" || host.endsWith(".local")) return true
            if (host.startsWith('[')) return isLocalIpv6(host.substring(1, host.length - 1))
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            val (a, b) = octets
            return a == 127 ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254)
        }

        // 回环 ::1、链路本地 fe80::/10、唯一本地地址 fc00::/7（IPv6 的“私有网段”）。
        private fun isLocalIpv6(address: String): Boolean {
            if (address == "::1") return true
            val first = address.substringBefore(':')
            if (first.isEmpty() || first.length > 4) return false
            val group = first.toIntOrNull(16) ?: return false
            return (group and 0xffc0) == 0xfe80 || (group and 0xfe00) == 0xfc00
        }
    }
}

/** [SignalUrl.parse] 的结果。 */
sealed interface SignalUrlResult {
    data class Valid(
        val url: SignalUrl,
    ) : SignalUrlResult

    data class Invalid(
        val error: SignalUrlError,
    ) : SignalUrlResult
}

enum class SignalUrlError {
    /** 格式不对（缺少 `://`、主机为空、端口非法、带用户名或查询参数等）。 */
    MALFORMED,

    /** 只支持 `wss://`，以及局域网调试用的 `ws://`。 */
    UNSUPPORTED_SCHEME,

    /** `ws://` 指向了公网主机：明文信令只允许局域网地址。 */
    INSECURE_PUBLIC_HOST,
}
