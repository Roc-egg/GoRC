package com.go.rc.core.protocol

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 客户端与信令服务器之间的 WebSocket 文本消息（docs/03-protocol-and-security.md §5）。
 *
 * 服务器只做设备登记、在线查询和消息转发；对端之间的内容放在 [Relay.payload] 里，服务器不解析。
 */
@Serializable
sealed interface SignalMessage {
    /** 客户端连上后的第一条消息：声明协议版本与设备身份公钥；已分配过设备码的设备带上 [deviceId]。 */
    @Serializable
    @SerialName("hello")
    data class Hello(
        val protocol: Int,
        /** Ed25519 身份公钥，32 字节，base64url 无填充。 */
        val publicKey: String,
        val platform: DevicePlatform,
        val appVersion: String,
        val deviceId: DeviceId? = null,
    ) : SignalMessage

    /** 服务器要求客户端证明持有身份私钥。 */
    @Serializable
    @SerialName("challenge")
    data class Challenge(
        /** 32 字节随机数，base64url 无填充。 */
        val nonce: String,
        val serverTime: Long,
    ) : SignalMessage

    /** 对 `"GoRC-signal-auth-v1" ‖ 0x00 ‖ 服务器主机名 ‖ 0x00 ‖ nonce ‖ publicKey` 的 Ed25519 签名。 */
    @Serializable
    @SerialName("auth")
    data class Auth(
        val signature: String,
    ) : SignalMessage

    /** 认证通过：返回绑定到该公钥的设备码，以及本次登录可用的 STUN/TURN 服务器。 */
    @Serializable
    @SerialName("welcome")
    data class Welcome(
        val deviceId: DeviceId,
        val iceServers: List<IceServerConfig>,
        val heartbeatSeconds: Int,
    ) : SignalMessage

    /** 查询目标设备是否在线。 */
    @Serializable
    @SerialName("lookup")
    data class Lookup(
        val requestId: String,
        val deviceId: DeviceId,
    ) : SignalMessage

    /** [Lookup] 的结果；在线时带上目标设备登记的身份公钥，供握手绑定身份。 */
    @Serializable
    @SerialName("presence")
    data class Presence(
        val requestId: String,
        val deviceId: DeviceId,
        val online: Boolean,
        val publicKey: String? = null,
    ) : SignalMessage

    /**
     * 对端消息转发。客户端发送时填 [to]；服务器投递时用已认证的发送方设备码填 [from]，忽略客户端自填的值。
     *
     * [payload] 是 [PeerMessage] 的 JSON 文本按 UTF-8 编码后的 base64url，上限 64 KiB。
     */
    @Serializable
    @SerialName("relay")
    data class Relay(
        val to: DeviceId? = null,
        val from: DeviceId? = null,
        val payload: String,
    ) : SignalMessage

    @Serializable
    @SerialName("ping")
    data class Ping(
        val timestamp: Long,
    ) : SignalMessage

    @Serializable
    @SerialName("pong")
    data class Pong(
        val timestamp: Long,
    ) : SignalMessage

    /** 请求失败；[requestId] 指向引起失败的请求（如有）。 */
    @Serializable
    @SerialName("error")
    data class Failure(
        val code: SignalErrorCode,
        val message: String,
        val requestId: String? = null,
    ) : SignalMessage
}

/** 信令错误码。 */
@Serializable
enum class SignalErrorCode {
    @SerialName("protocol_unsupported")
    PROTOCOL_UNSUPPORTED,

    @SerialName("auth_failed")
    AUTH_FAILED,

    @SerialName("device_offline")
    DEVICE_OFFLINE,

    @SerialName("rate_limited")
    RATE_LIMITED,

    @SerialName("payload_too_large")
    PAYLOAD_TOO_LARGE,

    @SerialName("bad_request")
    BAD_REQUEST,

    @SerialName("internal")
    INTERNAL,
}
