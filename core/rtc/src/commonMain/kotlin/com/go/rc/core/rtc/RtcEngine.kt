package com.go.rc.core.rtc

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.IceServerConfig

/**
 * WebRTC 传输的 Kotlin 侧抽象（ADR-004，docs/02-architecture.md §4）。
 *
 * - Android、桌面 JVM：JNI 调用原生引擎 libgorc_engine（libdatachannel）；
 * - iOS、HarmonyOS：cinterop 调用同一引擎的 C API；
 * - Web：浏览器 RTCPeerConnection。
 *
 * 视频帧不经过 Kotlin：采集、编码、RTP 打包与接收端解码、渲染都在原生引擎（Web 为浏览器）内完成，
 * Kotlin 只负责 SDP/ICE 信令、数据通道消息与媒体参数控制。
 */
interface RtcEngine {
    fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer
}

/** 建立一条对端连接所需的配置。 */
data class PeerConfig(
    val iceServers: List<IceServerConfig>,
    val iceTransportPolicy: IceTransportPolicy = IceTransportPolicy.ALL,
    /** 本端在会话中的角色，决定创建哪些媒体收发方向。 */
    val role: PeerRole,
    /** 本端 DTLS 证书指纹必须与认证握手中交换的一致；为 null 时由引擎生成一次性证书。 */
    val certificate: DtlsCertificate? = null,
)

/** 会话角色。 */
enum class PeerRole {
    /** 主控端：发送 offer，接收视频与光标，发送输入。 */
    CONTROLLER,

    /** 被控端：回复 answer，发送视频与光标，接收输入。 */
    CONTROLLED,
}

/** ICE 候选使用策略。 */
enum class IceTransportPolicy {
    /** 局域网、打洞、中继都尝试，择优使用。 */
    ALL,

    /** 只用 TURN 中继，用于隐藏双方公网地址。 */
    RELAY_ONLY,
}

/** DTLS 证书及其 SHA-256 指纹（`sha-256 AB:CD:...` 中的十六进制部分）。 */
class DtlsCertificate(
    val pem: String,
    val fingerprintSha256: String,
)

/** 一条对端连接。所有方法线程安全；回调在引擎线程上触发，实现方不得在回调里阻塞。 */
interface RtcPeer {
    suspend fun createOffer(): String

    suspend fun createAnswer(remoteOffer: String): String

    suspend fun setRemoteAnswer(answer: String)

    fun addRemoteCandidate(
        candidate: String,
        mid: String,
    )

    /** 打开 [DataChannelSpec] 定义的预协商通道。 */
    fun openChannel(spec: DataChannelSpec): RtcDataChannel

    /** 当前对端 DTLS 证书指纹；连接建立后必须与已认证 SDP 中的指纹比对一致。 */
    fun remoteFingerprint(): String?

    fun close()
}

/** 对端连接事件。 */
interface PeerListener {
    fun onLocalCandidate(
        candidate: String,
        mid: String,
    )

    fun onStateChanged(state: PeerState)

    /** ICE 选定或切换候选对时回调，界面据此显示局域网 / P2P / 中继。 */
    fun onPathChanged(path: ConnectionPath)
}

/** 对端连接状态，语义与 RTCPeerConnectionState 一致。 */
enum class PeerState {
    NEW,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    FAILED,
    CLOSED,
}

/** 一条数据通道。 */
interface RtcDataChannel {
    val spec: DataChannelSpec

    /** 发送缓冲中尚未发出的字节数；指针通道超过阈值时应丢弃旧位置而不是继续排队。 */
    val bufferedAmount: Long

    fun send(bytes: ByteArray)

    fun send(text: String)

    fun setListener(listener: DataChannelListener?)

    fun close()
}

/** 数据通道事件。 */
interface DataChannelListener {
    fun onOpen()

    fun onBinary(bytes: ByteArray)

    fun onText(text: String)

    fun onClosed()
}
