package com.go.rc.server

import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * 信令认证（docs/03 §5.1）：客户端用设备身份私钥对挑战签名，服务器用 hello 中的公钥验证。
 *
 * 只用 JDK 自带的 Ed25519 实现（JDK 15+），服务端不自行实现任何密码算法。
 */
internal object SignalAuth {
    const val NONCE_BYTES = 32
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    private val CONTEXT = "GoRC-signal-auth-v1".encodeToByteArray()

    /** Ed25519 SubjectPublicKeyInfo 的 DER 前缀（RFC 8410）：接上 32 字节原始公钥即得 X.509 编码。 */
    private val X509_PREFIX =
        byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    /**
     * 签名内容：`"GoRC-signal-auth-v1" ‖ 0x00 ‖ 服务器主机名（UTF-8） ‖ 0x00 ‖ nonce ‖ publicKey`。
     * 主机名取自客户端连接时使用的地址，服务器一侧取 WebSocket 升级请求的 Host 头，见 [hostnameFromHostHeader]。
     */
    fun signedMessage(
        hostname: String,
        nonce: ByteArray,
        publicKey: ByteArray,
    ): ByteArray =
        ByteArrayOutputStream()
            .apply {
                write(CONTEXT)
                write(0)
                write(hostname.encodeToByteArray())
                write(0)
                write(nonce)
                write(publicKey)
            }.toByteArray()

    /** 验证 Ed25519 签名；公钥或签名长度不对、编码非法时一律视为失败。 */
    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (publicKey.size != PUBLIC_KEY_BYTES || signature.size != SIGNATURE_BYTES) return false
        return try {
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(X509_PREFIX + publicKey))
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(message)
                verify(signature)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /**
     * 从 Host 头取签名用的主机名：去掉端口、IPv6 字面量去掉方括号、转小写。
     *
     * 用客户端实际连接的主机名而不是服务器自己配置的名字：同一个挑战被转发到另一台服务器时，
     * 另一台服务器看到的 Host 不同，签名就对不上（docs/03 §5.1）。
     */
    fun hostnameFromHostHeader(host: String?): String {
        val value = host?.trim().orEmpty()
        val withoutPort =
            if (value.startsWith("[")) {
                value.substringAfter('[').substringBefore(']')
            } else if (value.count { it == ':' } == 1) {
                value.substringBefore(':')
            } else {
                value
            }
        return withoutPort.lowercase()
    }
}
