package com.go.rc.core.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 经第三方公共服务器牵线时，两台设备之间的消息（docs/03 §5.4、ADR-040）。
 *
 * 公共服务器只会转发，不认识设备：找人与应答也由两端自己完成。整条消息加密并带发送方的身份签名，
 * 来源设备码由签名的公钥算出，所以不写在消息里。
 */
@Serializable
sealed interface PublicMessage {
    /** 问设备码的主人在不在；[reply] 为应答发到哪里。 */
    @Serializable
    @SerialName("find")
    data class Find(
        val requestId: String,
        val reply: PublicMailbox,
    ) : PublicMessage

    /** 对 [Find] 的应答；应答者的身份公钥就是签名用的那个。 */
    @Serializable
    @SerialName("found")
    data class Found(
        val requestId: String,
    ) : PublicMessage

    /** 握手与会话消息。[reply] 只在发往对方设备码的信箱时带上，对方据此回信。 */
    @Serializable
    @SerialName("relay")
    data class Relay(
        val message: PeerMessage,
        val reply: PublicMailbox? = null,
    ) : PublicMessage
}

/** 一次性的收信地址：主控端启动时随机生成，对方不必由设备码推算（那一步故意很慢）就能回信。 */
@Serializable
data class PublicMailbox(
    /** 公共服务器上的主题名，16 字节随机数的 base64url。 */
    val topic: String,
    /** 加密这个信箱里消息的 AES-256-GCM 密钥，32 字节，base64url。 */
    val key: String,
)
