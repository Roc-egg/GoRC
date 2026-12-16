package com.go.rc.core.session

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason

/** 连接目标：经信令服务器按设备码连接，或在局域网内按地址直连（二者至少有一个）。 */
data class SessionTarget(
    val deviceId: DeviceId? = null,
    /** 局域网直连地址 `host:port`，来自 mDNS 发现或用户手动输入。 */
    val lanAddress: String? = null,
) {
    init {
        require(deviceId != null || lanAddress != null) { "连接目标至少需要设备码或局域网地址" }
    }
}

/**
 * 主控端一次远程会话的状态（docs/02-architecture.md §6，界面文案见 docs/01-product-design.md §7）。
 *
 * ```
 * Idle → Resolving → Authenticating → AwaitingApproval → Negotiating → Connected ⇄ Reconnecting
 *                                     任一非终态 ──挂断/拒绝/失败/超时──→ Closed
 * ```
 */
sealed interface SessionState {
    data object Idle : SessionState

    /** 查询目标是否在线并取得其身份公钥；局域网直连时为建立 WebSocket。 */
    data class Resolving(
        val target: SessionTarget,
    ) : SessionState

    /** SPAKE2+ 口令认证中。 */
    data class Authenticating(
        val target: SessionTarget,
    ) : SessionState

    /** 认证已通过，等待被控端用户点击接受（无人值守策略下直接跳过）。 */
    data class AwaitingApproval(
        val target: SessionTarget,
    ) : SessionState

    /** 交换已加密的 SDP 与 ICE 候选，ICE 与 DTLS 握手中。 */
    data class Negotiating(
        val target: SessionTarget,
        val granted: Set<SessionPermission>,
    ) : SessionState

    data class Connected(
        val target: SessionTarget,
        val granted: Set<SessionPermission>,
        val path: ConnectionPath,
    ) : SessionState

    /** 传输中断后的 ICE 重启；[attempt] 从 1 开始。 */
    data class Reconnecting(
        val target: SessionTarget,
        val granted: Set<SessionPermission>,
        val attempt: Int,
    ) : SessionState

    /** 终态。 */
    data class Closed(
        val reason: CloseReason,
        val rejectReason: RejectReason? = null,
    ) : SessionState
}

/** 会话结束原因。 */
enum class CloseReason {
    LOCAL_HANGUP,
    REMOTE_HANGUP,
    REJECTED,
    PEER_OFFLINE,
    TIMEOUT,
    NETWORK_FAILED,
    PROTOCOL_ERROR,

    /** 已认证 SDP 中的 DTLS 指纹与实际握手证书不一致，疑似中间人；必须中止且不得自动重试。 */
    SECURITY_VIOLATION,
}

/** 驱动 [SessionState] 的事件。 */
sealed interface SessionEvent {
    data class Start(
        val target: SessionTarget,
    ) : SessionEvent

    data object PeerResolved : SessionEvent

    data object AuthSucceeded : SessionEvent

    data class Approved(
        val granted: Set<SessionPermission>,
    ) : SessionEvent

    data class TransportConnected(
        val path: ConnectionPath,
    ) : SessionEvent

    data object TransportLost : SessionEvent

    data class Rejected(
        val reason: RejectReason,
    ) : SessionEvent

    data class Failed(
        val reason: CloseReason,
    ) : SessionEvent

    /** 建链阶段的总超时；已连接后的心跳超时以 [TransportLost] 表达。 */
    data object SetupTimeout : SessionEvent

    data object LocalHangup : SessionEvent

    data object RemoteHangup : SessionEvent
}
