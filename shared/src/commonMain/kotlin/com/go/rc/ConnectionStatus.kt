package com.go.rc

import com.go.rc.core.model.DeviceId

/** 首页“允许远程控制本机”卡片上的服务器连接状态（docs/01 §8.1）。 */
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

/** 本机设备码（未知为 null）与连接状态。 */
internal data class LocalDeviceStatus(
    val deviceId: DeviceId?,
    val connection: ServerConnection,
)

/** 首页发起连接时的查找阶段（docs/01 §7.2 Resolving）。 */
internal sealed interface ConnectStatus {
    data object Idle : ConnectStatus

    data object Resolving : ConnectStatus

    /** 对方不在线，或服务器在 10 秒内没有回复。 */
    data object PeerOffline : ConnectStatus

    /** 本机没有连上信令服务器。 */
    data object NotConnected : ConnectStatus

    /** 服务器返回错误（如限流）。 */
    data object Failed : ConnectStatus
}
