package com.go.rc.server

import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.IceServerConfig
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 下发给客户端的 STUN/TURN 服务器与临时凭据（TURN REST API，coturn `use-auth-secret`）。
 *
 * username = `<过期 Unix 秒>:<设备码>`，credential = base64(HMAC-SHA1(secret, username))：coturn 用同一 secret 校验，
 * 信令服务与中继之间不需要共享任何状态；凭据过期后自动失效。
 */
internal class TurnCredentials(
    private val config: TurnConfig,
) {
    /** 配置了 TURN 地址却没有 secret 时无法签发凭据，启动时提示运维。 */
    val misconfigured: Boolean get() = config.turnUrls.isNotEmpty() && config.secret == null

    fun iceServers(
        deviceId: DeviceId,
        nowMillis: Long,
    ): List<IceServerConfig> {
        val servers = mutableListOf<IceServerConfig>()
        if (config.stunUrls.isNotEmpty()) servers += IceServerConfig(urls = config.stunUrls)
        val secret = config.secret
        if (secret != null && config.turnUrls.isNotEmpty()) {
            val expiresAt = nowMillis / 1000 + config.ttlSeconds
            val username = "$expiresAt:${deviceId.value}"
            servers += IceServerConfig(urls = config.turnUrls, username = username, credential = credentialFor(secret, username))
        }
        return servers
    }

    companion object {
        /** coturn 的校验方式：标准 base64（带填充）的 HMAC-SHA1。 */
        fun credentialFor(
            secret: String,
            username: String,
        ): String {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA1"))
            return Base64.getEncoder().encodeToString(mac.doFinal(username.encodeToByteArray()))
        }
    }
}
