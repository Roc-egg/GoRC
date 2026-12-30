package com.go.rc

import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.signal.LanAddress

/** 页面顶部显示的服务器连接状态（docs/01 §8.1）。 */
internal enum class ServerConnection {
    /** 没有内置服务器，用户也没填（ADR-020：官方域名未定期间的默认情况）。 */
    NOT_CONFIGURED,

    /** “仅局域网”模式：不连接任何服务器。 */
    LAN_ONLY,

    CONNECTING,
    ONLINE,

    /** 断线重连中、设备身份不可用等。 */
    OFFLINE,

    /** 设置里的服务器地址不合规（格式错误或 ws:// 指向公网）。 */
    INVALID_ADDRESS,
}

/** 本机设备码（未知为 null）、服务器连接状态与局域网地址（没有监听直连时为 null）。 */
internal data class LocalDeviceStatus(
    val deviceId: DeviceId?,
    val connection: ServerConnection,
    val lanAddress: LanAddress? = null,
    /** 经哪些公共服务器牵线（ADR-040），为它们的 id；用自己的服务器时为空。对方至少要选其中一个才找得到本机。 */
    val publicServers: Set<String> = emptySet(),
)

/** 首页发起连接的进度与失败原因（docs/01 §7.2、§7.8）。 */
internal sealed interface ConnectStatus {
    /** 正在进行（按钮置灰、可取消）。 */
    val inProgress: Boolean get() = false

    data object Idle : ConnectStatus

    data object Resolving : ConnectStatus {
        override val inProgress: Boolean get() = true
    }

    /** SPAKE2+ 口令认证中。 */
    data object Authenticating : ConnectStatus {
        override val inProgress: Boolean get() = true
    }

    /** 认证通过，等待对方点击接受。 */
    data object AwaitingApproval : ConnectStatus {
        override val inProgress: Boolean get() = true
    }

    /** 握手完成，正在建立加密的媒体连接；连上后切换到会话页。 */
    data object Negotiating : ConnectStatus {
        override val inProgress: Boolean get() = true
    }

    /** 本机不能发起加密连接：原生引擎、设备身份或握手原语不可用。 */
    data object Unsupported : ConnectStatus

    /** 浏览器里没有 RTCPeerConnection：多半被防 WebRTC 泄漏的扩展或浏览器设置关掉了，用户自己就能恢复。 */
    data object WebRtcDisabled : ConnectStatus

    /** 网页不在安全上下文里（[AppEnvironment.secureContext]）：一打开就说明，不等用户输完地址和密码才失败。 */
    data object InsecurePage : ConnectStatus

    /** 握手失败，或已建立的会话被对方结束、因篡改中止。 */
    data class Ended(
        val reason: CloseReason,
        val rejectReason: RejectReason? = null,
        val retryAfterSeconds: Int? = null,
    ) : ConnectStatus

    /** 想传文件，但对方没有这个功能（多半是旧版本），或没有给这项权限。 */
    data object FilesUnavailable : ConnectStatus

    /** 对方不在线，或服务器在 10 秒内没有回复。 */
    data object PeerOffline : ConnectStatus

    /** 经公共服务器没有等到对方应答：对方不在线，或两边没有选同一个服务器，分不清是哪一种。 */
    data object PeerNotFound : ConnectStatus

    /** 经公共服务器找到了对方，但两边的网络打不通，又没有中继可用。 */
    data object NoDirectPath : ConnectStatus

    /** 本机没有连上信令服务器。 */
    data object NotConnected : ConnectStatus

    /** 局域网直连连不上（对方没开 Go远程、关了局域网直连、不在同一网段，或地址上已不是所选设备）。 */
    data object LanUnreachable : ConnectStatus

    /** 打开了“强制中继”，而对方只能按局域网地址直连（不知道它的设备码）。 */
    data object RelayOnly : ConnectStatus

    /** 打开了“强制中继”，但服务器没有提供中继。 */
    data object NoRelay : ConnectStatus

    /** 服务器返回错误（如限流）。 */
    data object Failed : ConnectStatus
}
