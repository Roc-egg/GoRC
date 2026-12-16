package com.go.rc.core.signal

import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.SignalErrorCode

/** 信令连接状态（docs/02 §6.1）。 */
sealed interface SignalState {
    /** 未启动：没有配置服务器、处于“仅局域网”模式，或已停止。 */
    data object Idle : SignalState

    /** 正在建立 WebSocket 连接；[attempt] 从 1 开始，连上后归零重新计数。 */
    data class Connecting(
        val attempt: Int,
    ) : SignalState

    /** 已连上，正在用设备身份认证（hello → challenge → auth）。 */
    data object Authenticating : SignalState

    data class Online(
        val deviceId: DeviceId,
        val iceServers: List<IceServerConfig>,
        val heartbeatSeconds: Int,
    ) : SignalState

    /** 连接断开，[delayMillis] 后第 [attempt] 次重连。 */
    data class WaitingToReconnect(
        val attempt: Int,
        val delayMillis: Long,
        val cause: SignalFailure,
    ) : SignalState

    /** 不会自动重试的失败（地址非法、设备身份不可用、协议版本不支持）；修改设置后重新 [SignalClient.start]。 */
    data class Failed(
        val cause: SignalFailure,
    ) : SignalState
}

/** 一次信令会话结束的原因。 */
sealed interface SignalFailure {
    /** 是否值得按退避自动重连。 */
    val retryable: Boolean get() = true

    data class InvalidUrl(
        val error: SignalUrlError,
    ) : SignalFailure {
        override val retryable: Boolean get() = false
    }

    /** 读取设备身份或签名失败（安全存储不可用、身份尚未实现等）。 */
    data object IdentityUnavailable : SignalFailure {
        override val retryable: Boolean get() = false
    }

    /** 服务器在认证阶段返回错误；协议版本不支持时不重试，其他（如限流、认证失败）按退避重试。 */
    data class Rejected(
        val code: SignalErrorCode,
    ) : SignalFailure {
        override val retryable: Boolean get() = code != SignalErrorCode.PROTOCOL_UNSUPPORTED
    }

    /** 连不上服务器（DNS、TCP、TLS 或 WebSocket 升级失败）。 */
    data object ConnectFailed : SignalFailure

    /** 连上后在时限内没完成认证。 */
    data object HandshakeTimeout : SignalFailure

    /** 在线期间超过两个心跳周期没收到任何消息。 */
    data object HeartbeatTimeout : SignalFailure

    /** 服务器关闭了连接或网络中断。 */
    data object ConnectionClosed : SignalFailure

    /** 服务器发来不符合协议顺序或无法解析的认证消息。 */
    data object ProtocolViolation : SignalFailure
}

/** [SignalClient.lookup] 的结果。 */
sealed interface LookupResult {
    /** 对方在线；[publicKey] 为服务器登记的身份公钥（base64url），握手时用于绑定身份。 */
    data class Online(
        val publicKey: String?,
    ) : LookupResult

    data object Offline : LookupResult

    /** 本机当前没有连上信令服务器。 */
    data object NotConnected : LookupResult

    /** 服务器在时限内没有回复（docs/01 §7.2：按“对方不在线”提示）。 */
    data object TimedOut : LookupResult

    data class Failed(
        val code: SignalErrorCode,
    ) : LookupResult
}

/** 经服务器转发、来自 [from] 的对端消息；[from] 由服务器按已认证身份填写，不可伪造。 */
data class IncomingRelay(
    val from: DeviceId,
    val message: PeerMessage,
)

/**
 * 按服务器记住分配到的设备码：重连时在 hello 中带上，界面离线时也能显示。不同服务器分配的设备码不同。
 */
interface DeviceIdStore {
    suspend fun load(serverKey: String): DeviceId?

    suspend fun save(
        serverKey: String,
        deviceId: DeviceId,
    )
}

/** 超时与重连参数；默认值见 docs/02 §6.1。 */
data class SignalClientConfig(
    val connectTimeoutMillis: Long = 10_000,
    /** 服务器 10 秒内未完成认证即断开（docs/03 §5.3），客户端用同样的时限。 */
    val handshakeTimeoutMillis: Long = 10_000,
    /** docs/01 §7.2 “正在查找设备…”的超时。 */
    val lookupTimeoutMillis: Long = 10_000,
    /** 超过这么多个心跳周期没收到任何消息就判定连接已死。 */
    val idleTimeoutHeartbeats: Int = 2,
    val backoffBaseMillis: Long = 1_000,
    val backoffMaxMillis: Long = 60_000,
)
