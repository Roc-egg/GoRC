package com.go.rc.core.protocol

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 主控端与被控端之间的握手消息，经信令服务器 [SignalMessage.Relay] 或局域网直连 WebSocket 传递
 * （docs/03-protocol-and-security.md §6）。
 *
 * 认证阶段（connect → pake-*，或信任设备的 connect → trust-*）按设计可在不可信通道上明文传输；
 * 认证完成后的一切内容（SDP、ICE 候选、授权结果）都放进 [Sealed] 用会话密钥加密。
 */
@Serializable
sealed interface PeerMessage {
    /** 同一次连接尝试的随机标识（16 字节 base64url），用于关联消息并进入密钥派生的上下文。 */
    val sessionId: String

    /** 主控端发起连接。 */
    @Serializable
    @SerialName("connect")
    data class Connect(
        override val sessionId: String,
        val protocol: Int,
        val controller: PeerIdentity,
        val method: AuthMethod,
        val requested: Set<SessionPermission>,
        /** [AuthMethod.TRUSTED_DEVICE] 时主控端的临时 P-256 公钥（docs/03 §6.4）；口令连接没有。 */
        val ephemeral: String? = null,
        /** [AuthMethod.PASSWORD] 时填的是固定密码（ADR-046），被控端用它的验证值；旧版本忽略，按临时密码验证。 */
        val permanent: Boolean = false,
    ) : PeerMessage

    /** 被控端返回口令派生参数；同一口令的参数不变，主控端可以缓存以省一次往返。 */
    @Serializable
    @SerialName("pake-params")
    data class PakeParams(
        override val sessionId: String,
        val salt: String,
        val kdf: KdfParams,
    ) : PeerMessage

    /** 主控端（SPAKE2+ 证明方）的公开份额 shareP。 */
    @Serializable
    @SerialName("pake-share")
    data class PakeShare(
        override val sessionId: String,
        val shareP: String,
    ) : PeerMessage

    /** 被控端（SPAKE2+ 验证方）的公开份额 shareV 与确认值 confirmV，并公开自己的身份。 */
    @Serializable
    @SerialName("pake-reply")
    data class PakeReply(
        override val sessionId: String,
        val controlled: PeerIdentity,
        val shareV: String,
        val confirmV: String,
    ) : PeerMessage

    /** 主控端确认值 confirmP；被控端校验通过后双方得到同一会话密钥。 */
    @Serializable
    @SerialName("pake-confirm")
    data class PakeConfirm(
        override val sessionId: String,
        val confirmP: String,
    ) : PeerMessage

    /** 信任设备免密连接（docs/03 §6.4）：被控端的身份、临时公钥与对转录的签名。 */
    @Serializable
    @SerialName("trust-reply")
    data class TrustReply(
        override val sessionId: String,
        val controlled: PeerIdentity,
        val ephemeral: String,
        val signature: String,
    ) : PeerMessage

    /** 主控端对同一转录的签名；被控端校验通过后双方得到同一会话密钥。 */
    @Serializable
    @SerialName("trust-confirm")
    data class TrustConfirm(
        override val sessionId: String,
        val signature: String,
    ) : PeerMessage

    /** 任一方拒绝或中止本次连接。 */
    @Serializable
    @SerialName("reject")
    data class Reject(
        override val sessionId: String,
        val reason: RejectReason,
        val retryAfterSeconds: Int? = null,
        /**
         * 被控端用户已经同意，但会话要由本机的另一个进程接手（iOS 27 以下的广播扩展，ADR-032）：主控端随即以
         * [AuthMethod.TRUSTED_DEVICE] 重连一次。局域网直连时为同一 IP 上的新端口，经服务器时为 0（仍连同一设备码）。
         * [reason] 填 [RejectReason.BUSY]：旧版本不认识这个字段，按“对方正忙”显示。
         */
        val movedTo: Int? = null,
    ) : PeerMessage

    /** 用会话密钥 AEAD 加密的 [SealedBody]；[seq] 每个方向从 0 递增，参与 nonce 构造并用于防重放。 */
    @Serializable
    @SerialName("sealed")
    data class Sealed(
        override val sessionId: String,
        val seq: Long,
        val ciphertext: String,
    ) : PeerMessage
}

/** 一端的身份信息；仅局域网模式下没有服务器分配的设备码。 */
@Serializable
data class PeerIdentity(
    val deviceId: DeviceId? = null,
    /** Ed25519 身份公钥，32 字节 base64url。 */
    val publicKey: String,
    val name: String,
    val platform: DevicePlatform,
)

/** 认证方式。 */
@Serializable
enum class AuthMethod {
    /** 临时或固定访问密码，走 SPAKE2+。 */
    @SerialName("password")
    PASSWORD,

    /** 被控端信任过的设备凭身份密钥签名认证，不用口令（docs/03 §6.4）。 */
    @SerialName("trusted")
    TRUSTED_DEVICE,
}

/** 口令派生参数（Argon2id）。 */
@Serializable
data class KdfParams(
    val algorithm: String = "argon2id",
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
)

/** 拒绝原因。 */
@Serializable
enum class RejectReason {
    @SerialName("bad_password")
    BAD_PASSWORD,

    @SerialName("user_declined")
    USER_DECLINED,

    @SerialName("locked_out")
    LOCKED_OUT,

    @SerialName("busy")
    BUSY,

    @SerialName("protocol_unsupported")
    PROTOCOL_UNSUPPORTED,

    @SerialName("not_allowed")
    NOT_ALLOWED,

    @SerialName("timeout")
    TIMEOUT,

    /** 被控端没有信任这台设备（或已取消）；只用来答复 [AuthMethod.TRUSTED_DEVICE]，主控端改为询问口令。 */
    @SerialName("not_trusted")
    NOT_TRUSTED,
}

/** [PeerMessage.Sealed] 解密后的内容。 */
@Serializable
sealed interface SealedBody {
    /**
     * 身份证明：用 Ed25519 身份私钥对 `"GoRC-identity-v1" ‖ 0x00 ‖ SHA-256(SPAKE2+ 转录 TT)` 的签名。
     *
     * SPAKE2+ 只证明对方知道口令，不证明它持有所声明的身份公钥；双方认证后第一条 Sealed 消息必须是它，
     * 验签失败按安全违规中止。信任设备、安全码都依赖这一步（docs/03-protocol-and-security.md §6.3）。
     */
    @Serializable
    @SerialName("identity-proof")
    data class IdentityProof(
        val signature: String,
    ) : SealedBody

    /** 被控端用户批准连接（信任的设备可按设置直接批准），并告知最终授予的权限。 */
    @Serializable
    @SerialName("accepted")
    data class Accepted(
        val granted: Set<SessionPermission>,
        /** 被控端信任主控端：以后可以用 [AuthMethod.TRUSTED_DEVICE] 免密连接（docs/03 §6.4）。 */
        val trusted: Boolean = false,
    ) : SealedBody

    /**
     * 主控端的 SDP offer；其中的 DTLS 指纹因此得到会话密钥的认证。
     * [generation] 为第几代媒体连接（docs/03 §6.7）：第一次为 0，断线重连时主控端在同一会话里发更新一代的 offer。
     */
    @Serializable
    @SerialName("offer")
    data class Offer(
        val sdp: String,
        val generation: Int = 0,
        /**
         * 走中继时试直连（ADR-033）：并行建立，不替换正在用的连接，双方都不使用 TURN。只发给在 `caps` 里声明了
         * [ControlMessage.Capabilities.switchesLink] 的被控端——旧版本会把它当成断线重连，换掉好好的连接。
         */
        val direct: Boolean = false,
    ) : SealedBody

    /** 被控端的 SDP answer；[generation] 与所答复的 offer 相同。 */
    @Serializable
    @SerialName("answer")
    data class Answer(
        val sdp: String,
        val generation: Int = 0,
    ) : SealedBody

    /** Trickle ICE 候选；[candidate] 为空串表示收集结束。[generation] 为所属那一代连接，旧连接的候选对方直接丢弃。 */
    @Serializable
    @SerialName("candidate")
    data class Candidate(
        val candidate: String,
        val mid: String,
        val generation: Int = 0,
    ) : SealedBody

    /** 结束会话。 */
    @Serializable
    @SerialName("bye")
    data class Bye(
        val reason: String,
    ) : SealedBody
}
