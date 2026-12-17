package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 本机在握手中的身份：身份私钥只在 [identity] 里，[name] 与 [platform] 显示在对方的确认窗口上。 */
class LocalDevice(
    val identity: IdentityKeyStore,
    val name: String,
    val platform: DevicePlatform,
    /** 本机当前的设备码（信令在线时由服务器分配）；仅供对方显示，对方以服务器认证的来源为准。 */
    val deviceId: () -> DeviceId?,
)

/** 握手各步的时限（docs/01 §7.2）。 */
data class HandshakeTimeouts(
    /** 等待对端每一条握手消息（含对方计算 Argon2id 的时间）。 */
    val stepMillis: Long = 15_000,
    /** 被控端确认窗口：30 秒无操作视为拒绝（docs/01 §7.3）。 */
    val approvalMillis: Long = 30_000,
    /** 主控端等待对方点击接受：比确认窗口多留一点，让被控端先超时并回 reject。 */
    val awaitApprovalMillis: Long = 40_000,
)

/** 主控端握手进度，对应 [com.go.rc.core.session.SessionState] 的 Authenticating / AwaitingApproval。 */
enum class HandshakeStage {
    AUTHENTICATING,
    AWAITING_APPROVAL,
}

/** 握手结果。 */
sealed interface HandshakeOutcome {
    /** 双方完成 SPAKE2+、identity-proof 与被控端确认，得到可收发 Sealed 消息的会话。 */
    class Established(
        val session: SecureSession,
    ) : HandshakeOutcome

    /**
     * 握手失败。[reason] 为 [CloseReason.REJECTED] 时 [rejectReason] 给出界面文案依据（docs/01 §7.8），
     * 锁定时 [retryAfterSeconds] 为剩余秒数。
     */
    data class Failed(
        val reason: CloseReason,
        val rejectReason: RejectReason? = null,
        val retryAfterSeconds: Int? = null,
    ) : HandshakeOutcome
}

/** 被控端确认窗口需要的信息（docs/01 §8.4）。 */
data class ApprovalRequest(
    val sessionId: String,
    /** 对方自报的名称与平台；身份公钥已经 identity-proof 验证。 */
    val peerName: String,
    val peerPlatform: DevicePlatform,
    /** 来源：经服务器时是服务器认证的设备码，局域网直连时是对方的连接（确认窗口显示其 IP，docs/03 §10）。 */
    val peer: PeerAddress,
    /** 双方身份公钥的安全码（docs/03 §6.5）。 */
    val safetyNumber: String,
    /** 对方申请的权限；不含本机平台不支持的部分。 */
    val requested: Set<SessionPermission>,
)

/**
 * 被控端用户的确认：返回同意授予的权限，拒绝返回 null。超过 [HandshakeTimeouts.approvalMillis] 时调用会被取消，
 * 实现方应在取消时关闭窗口。只有在口令认证与 identity-proof 都通过后才会被调用（docs/03 §6.1）。
 */
fun interface ApprovalPrompt {
    suspend fun requestApproval(request: ApprovalRequest): Set<SessionPermission>?
}

/** 协议里二进制字段一律 base64url 无填充（docs/03 §3）；解码时容忍误带的填充，非法输入返回 null。 */
@OptIn(ExperimentalEncodingApi::class)
internal object Base64Url {
    private val encoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val decoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    fun encode(bytes: ByteArray): String = encoder.encode(bytes)

    fun decode(text: String): ByteArray? =
        try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
}
