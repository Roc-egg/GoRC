package com.go.rc.core.protocol

import kotlinx.serialization.Serializable

/**
 * 一组 STUN/TURN 服务器，字段与 W3C RTCIceServer 一致。
 *
 * TURN 凭据由信令服务器按 TURN REST API 约定临时签发（用户名含过期时间），客户端也可在设置里手工配置。
 */
@Serializable
data class IceServerConfig(
    /** 例如 `stun:stun.example.com:3478`、`turn:turn.example.com:3478?transport=udp`、`turns:turn.example.com:443`。 */
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
)
