package com.go.rc.core.protocol

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 局域网直连信令 `/v1/lan` 上被控端发出的第一帧（docs/03 §10）；之后的每帧都是 [PeerMessage]。
 * 单独成一个密封类型而不并入 [PeerMessage]：它不属于任何会话（没有 sessionId），只出现在连接开头。
 */
@Serializable
sealed interface LanMessage {
    /**
     * 被控端的身份：[publicKey] 供主控端作为 SPAKE2+ 的 idVerifier。整条消息未经认证，
     * 冒充者没有密码也完成不了握手；[deviceId] 只用于显示，不作为身份。
     */
    @Serializable
    @SerialName("lan-hello")
    data class Hello(
        val protocol: Int,
        /** Ed25519 身份公钥，32 字节，base64url 无填充。 */
        val publicKey: String,
        val name: String,
        val platform: DevicePlatform,
        val deviceId: DeviceId? = null,
    ) : LanMessage
}
