package com.go.rc.core.signal

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 签名内容的域分隔前缀（docs/03 §5.1），换版本时改这里，旧签名就不能被挪用。 */
internal const val SIGNAL_AUTH_CONTEXT = "GoRC-signal-auth-v1"

/** 服务器挑战随机数与身份公钥的长度（字节）。 */
internal const val NONCE_SIZE = 32
internal const val PUBLIC_KEY_SIZE = 32

/**
 * 认证签名的内容：`"GoRC-signal-auth-v1" ‖ 0x00 ‖ 主机名(UTF-8) ‖ 0x00 ‖ nonce ‖ publicKey`。
 *
 * 含主机名是为了防止恶意服务器把另一台服务器的挑战转给客户端签名后冒用。
 */
internal fun signalAuthMessage(
    host: String,
    nonce: ByteArray,
    publicKey: ByteArray,
): ByteArray {
    val separator = byteArrayOf(0)
    return SIGNAL_AUTH_CONTEXT.encodeToByteArray() + separator + host.encodeToByteArray() + separator + nonce + publicKey
}

/** 协议里二进制字段一律 base64url 无填充（docs/03 §3）；解码时容忍对方误带的填充。 */
@OptIn(ExperimentalEncodingApi::class)
internal object Base64Url {
    private val encoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val decoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    fun encode(bytes: ByteArray): String = encoder.encode(bytes)

    /** 非法输入返回 null。 */
    fun decode(text: String): ByteArray? =
        try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
}
