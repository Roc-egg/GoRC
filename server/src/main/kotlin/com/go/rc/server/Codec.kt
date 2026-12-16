package com.go.rc.server

import java.util.Base64

/** 线协议的二进制字段一律 base64url 无填充（docs/03 §3）。 */
internal object Base64Url {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /** 非法输入返回 null，由调用方回 `bad_request`。 */
    fun decodeOrNull(text: String): ByteArray? =
        try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
}

/**
 * 日志里的 IP 打码（docs/05 §6）：IPv4 保留前两段，IPv6 保留前两组。
 *
 * 服务端按 docs/02 §2 只依赖 model 与 protocol，不能用客户端的 core:log，这里只实现服务端需要的最小版本。
 */
internal fun maskIp(address: String): String {
    val host = address.removePrefix("[").substringBefore(']').substringBefore('%')
    return when {
        host.count { it == '.' } == 3 && host.all { it.isDigit() || it == '.' } -> {
            host.split('.').take(2).joinToString(".") + ".x.x"
        }

        host.contains(':') -> {
            host
                .split(':')
                .filter(String::isNotEmpty)
                .take(2)
                .joinToString(":") + ":x:x"
        }

        else -> {
            "[ip]"
        }
    }
}
