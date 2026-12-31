package com.go.rc.core.rtc

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.InputObstacle

/**
 * WebRTC 传输的 Kotlin 侧抽象（ADR-004，docs/02-architecture.md §4）。
 *
 * - Android、桌面 JVM：JNI 调用原生引擎 libgorc_engine（libdatachannel）；
 * - iOS、HarmonyOS：cinterop 调用同一引擎的 C API；
 * - Web：浏览器 RTCPeerConnection（B8，尚未实现，[platformRtcEngine] 返回 null）。
 *
 * 视频帧不经过 Kotlin：采集、编码、RTP 打包与接收端解码、渲染都在原生引擎（Web 为浏览器）内完成，
 * Kotlin 只负责 SDP/ICE 信令、数据通道消息与媒体参数控制。
 */
interface RtcEngine {
    fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer

    /**
     * 被控端的屏幕采集权限：已授权返回 true；[request] 为 true 且未授权时弹出系统授权提示
     * （macOS“屏幕录制”，授权后通常要重启应用才生效）。不支持被控的平台返回 null。
     */
    fun screenCapturePermission(request: Boolean): Boolean?

    /** 被控会话真正结束时收回屏幕共享（鸿蒙，ADR-031）；断线重连期间不调用，否则系统会再弹一次授权。其他平台什么也不做。 */
    fun stopScreenCapture() = Unit

    /** 被控端的输入注入；本平台不能被控制或引擎还没有实现时为 null（ADR-023 先做 macOS）。 */
    val inputInjector: InputInjector?

    /** 本机可以采集的显示器（主显示器在前，其余按桌面上从左到右）；不支持被控的平台为空。 */
    fun displays(): List<DisplayDescriptor>

    /** 被控端读取本机光标（docs/04 §7 光标分离）；本平台不能被控或引擎还没有实现时为 null。 */
    val cursorReader: CursorReader?

    /**
     * 引擎单调时钟（微秒）：与视频的采集时间戳同源。clock-ping/pong 的时间戳都用它，主控端据此把被控端的采集时刻
     * 换算到本机、得出端到端延迟（docs/03 §9.2）。
     */
    fun clockMicros(): Long

    /** 被控端的隐私屏（ADR-034）；本系统不能提供时为 null。 */
    val privacyScreen: PrivacyScreen? get() = null

    /** 被控端锁定当前用户的会话，等同于用户自己锁屏；本系统不能提供时为 null。能锁屏的不一定有隐私屏（Linux，ADR-036）。 */
    val sessionLock: SessionLock? get() = null

    /** 被控端的自动解锁（ADR-035）；只有 macOS 能做到，其他平台为 null。 */
    val sessionUnlock: SessionUnlock? get() = null

    /** 被控端能不能采集系统正在播放的声音（ADR-045）；不申请权限。 */
    val capturesAudio: Boolean get() = false
}

/** 自动解锁（ADR-035）。都会阻塞，不要在界面线程上调用。密码为 UTF-8 字节，不保存、不写日志。 */
interface SessionUnlock {
    fun isLocked(): Boolean

    /** 点亮屏幕并等显示器可用；失败返回 false。 */
    fun wake(): Boolean

    /** 当前用户的登录密码对不对；查不了返回 null。 */
    fun checkPassword(password: ByteArray): Boolean?

    fun unlock(password: ByteArray): UnlockResult
}

enum class UnlockResult {
    /** 解开了，或本来就没有锁。 */
    UNLOCKED,

    /** 密码不对（多半是改过了）：不能再试，多次输错系统会锁定账户。 */
    WRONG_PASSWORD,

    /** 没有权限、超时等，与密码无关。 */
    FAILED,
}

/**
 * 隐私屏（docs/01 §8.4、ADR-034）：盖住本机的屏幕，旁边的人看不到桌面，主控端看到的画面不变。
 * 都要等系统更新采集的内容，不要在界面线程上调用；失败只返回 false，由调用方决定怎么提示。
 */
interface PrivacyScreen {
    /** 盖住 [covers] 里的显示器，其余的撤掉；不能把它排除在采集之外时什么也不显示并返回 false。 */
    fun show(covers: List<PrivacyCover>): Boolean

    fun hide(): Boolean
}

/** 锁屏；会等系统响应，不要在界面线程上调用。失败只返回 false。 */
fun interface SessionLock {
    fun lock(): Boolean
}

/** 盖住一块显示器的图：[bgra] 为 [width] × [height] × 4 字节，不透明。 */
class PrivacyCover(
    val displayId: Long,
    val width: Int,
    val height: Int,
    val bgra: ByteArray,
)

/**
 * 被控端的光标读取：位置与形状编号以显示器刷新率读取，编号变化时取一次形状对象（docs/03 §9.4 的格式），
 * 经 `gorc-cursor` 与 `gorc-aux` 发给主控端本地绘制。失败只返回 null，不抛异常。
 */
interface CursorReader {
    /** 光标相对 [displayId]（0 为主显示器）的状态；显示器不存在或读取失败时为 null。 */
    fun state(displayId: Long): CursorSample?

    /** 编号为 [shapeId] 的形状对象；已不在缓存里时为 null。 */
    fun shape(shapeId: Long): ByteArray?
}

/** 一次光标读取：坐标为相对显示器的归一化值 0–65535；[shapeId] 为 0 表示还没有取到形状。 */
data class CursorSample(
    val visible: Boolean,
    val x: Int,
    val y: Int,
    val shapeId: Long,
)

/** 被控端的一块显示器（docs/04 §7）。 */
data class DisplayDescriptor(
    /** 平台显示器 id，连接期间不变；切换采集与输入映射都用它。 */
    val id: Long,
    val x: Int,
    val y: Int,
    /** 像素尺寸。 */
    val width: Int,
    val height: Int,
    val refreshRate: Int,
    /** 系统缩放：Retina 为 200，Windows 为 DPI / 96 × 100。 */
    val scalePercent: Int,
    val primary: Boolean,
    /** 显示器名称（如“DELL U2720Q”）；取不到时为空串。 */
    val name: String,
)

/**
 * 被控端的输入注入（docs/02 §4.2、docs/03 §9.3）：主控端的事件经会话层检查授权后在这里注入本机，效果与本机键鼠相同。
 *
 * 坐标是被采集显示器上的归一化值 0–65535，按钮与修饰键位图与 RealtimeCodec 相同。逐事件调用，
 * 失败只返回 false 不抛异常：调用发生在数据通道回调线程上，单个事件失败不应打断会话。实现内部串行化，可从任意线程调用。
 */
interface InputInjector {
    /** 已授权返回 true；[request] 为 true 且未授权时弹出系统授权提示（macOS“辅助功能”，授权后无须重启）。 */
    fun hasPermission(request: Boolean): Boolean

    /** 指针移到 (x, y) 并把按钮状态设为 [buttons]：新按下的发按下、松开的发抬起，按住时的移动是拖动。 */
    fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Boolean

    /** 单位 1/120 格；[deltaY] > 0 向上滚，[deltaX] > 0 向右滚。 */
    fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Boolean

    /** 按物理键位（USB HID 用法码）注入；[modifiers] 为这次按键之后的修饰键位图。 */
    fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Boolean

    /** 直接输入文本（主控端输入法上屏的文字），不经本机键盘布局。 */
    fun text(text: String): Boolean

    /** 抬起仍按着的全部按钮与按键：会话结束时调用，避免对方断开后按键“卡住”。 */
    fun releaseAll()

    /** 之后的指针坐标映射到 [displayId]（0 为主显示器），与正在采集的显示器一致；显示器不存在返回 false。 */
    fun setDisplay(displayId: Long): Boolean

    /** 注入眼下为什么不起作用。系统可能悄悄丢弃注入的事件（Windows），上面的调用照样返回 true。 */
    fun obstacle(): InputObstacle = InputObstacle.NONE
}

/**
 * 当前平台的 [RtcEngine]：有原生引擎的平台加载引擎（找不到引擎库时抛出 core:engine 的 EngineUnavailableException），
 * Web 暂未实现，返回 null。
 */
expect fun platformRtcEngine(): RtcEngine?

/** 建立一条对端连接所需的配置。 */
data class PeerConfig(
    val iceServers: List<IceServerConfig>,
    val iceTransportPolicy: IceTransportPolicy = IceTransportPolicy.ALL,
    /** 本端在会话中的角色，决定创建哪些媒体收发方向。 */
    val role: PeerRole,
    /** 本端 DTLS 证书指纹必须与认证握手中交换的一致；为 null 时由引擎生成一次性证书（原生引擎目前只支持 null）。 */
    val certificate: DtlsCertificate? = null,
    /** 只在该地址上收集主机候选；null 为所有网卡。只用于诊断与测试（如 "127.0.0.1"），正式会话不要设置。 */
    val bindAddress: String? = null,
    /** 带上被控端的声音（ADR-045）：会话授予了 audio 才为 true。主控端据此在 offer 里要，被控端据此接受。 */
    val audio: Boolean = false,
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

/**
 * 一条对端连接。所有方法线程安全；回调在引擎线程上触发，实现方不得在回调里阻塞，
 * 也不要在回调里同步调用 [close]（投递到会话的事件通道后再关）。
 *
 * 信令顺序（docs/03 §6.1）：主控端 [createOffer] → 经 Sealed 消息发给被控端 → 被控端 [createAnswer] →
 * 主控端 [setRemoteAnswer]；双方的 [PeerListener.onLocalCandidate] 逐条经 Sealed 消息发给对方，收到后 [addRemoteCandidate]。
 * 候选与 offer/answer 的到达先后不影响结果：远端描述设置前到达的候选由引擎暂存。
 */
interface RtcPeer {
    /** 主控端：生成 offer（含 5 条预协商数据通道与 recvonly 的 H.264 视频）。 */
    suspend fun createOffer(): String

    /** 被控端：设置远端 offer 并生成 answer（视频 sendonly）。 */
    suspend fun createAnswer(remoteOffer: String): String

    /** 主控端：设置被控端的 answer。 */
    suspend fun setRemoteAnswer(answer: String)

    fun addRemoteCandidate(
        candidate: String,
        mid: String,
    )

    /**
     * 取 [DataChannelSpec] 定义的预协商通道。全部通道在创建连接时就已建好，这里只返回同一个对象；
     * 监听器应在交换 SDP 之前设置。
     */
    fun openChannel(spec: DataChannelSpec): RtcDataChannel

    /**
     * DTLS 握手中对端出示的证书指纹（`sha-256 AB:CD:…`，与 SDP 的 a=fingerprint 值同格式）；握手完成前为 null。
     * 连接建立后必须与已认证 SDP 中的指纹比对一致，否则按 SECURITY_VIOLATION 中止（docs/03 §6.6）。
     */
    fun remoteFingerprint(): String?

    /**
     * 被控端：开始采集并推流（docs/04）。连接建立前调用也可以，视频轨打开后才真正发送并补关键帧。
     * 会等待系统枚举显示器（通常数十毫秒），不要在界面线程调用。
     */
    fun startVideoSender(config: VideoSenderConfig = VideoSenderConfig()): VideoStartResult

    fun stopVideoSender()

    /** 被控端：下一帧编为关键帧。 */
    fun requestKeyframe()

    /**
     * 被控端：推流中调整长边上限、帧率与码率（画质档位与画质控制器下发，docs/04 §3）；≤ 0 的参数保持不变。
     * 不阻塞，引擎在采集线程的下一次处理时生效。未推流或连接已关闭返回 false。
     */
    fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ): Boolean

    /** 被控端：推流状态（采集显示器的原始参数与当前编码参数）；未推流或连接已关闭时为 null。 */
    fun videoSenderState(): VideoSenderState?

    /**
     * 被控端：推流中改为采集 [displayId]（0 为主显示器，docs/04 §7）。不阻塞，之后第一帧为关键帧。
     * 显示器不存在、未推流或连接已关闭返回 false。
     */
    fun selectVideoSenderDisplay(displayId: Long): Boolean

    /**
     * 被控端：推流中切换是否把光标画进画面。主控端声明自己绘制光标（`caps.drawsCursor`）后关掉，免得画面里再有一个
     * 慢半拍的光标。不阻塞；未推流或连接已关闭返回 false。
     */
    fun showVideoSenderCursor(show: Boolean): Boolean

    /**
     * 主控端：开始接收并解码，不改变渲染目标（会话层在连接建立后调用）；已设置过渲染目标时直接渲染到它。
     * 已开始时什么也不做。
     */
    fun startVideoReceiver(): VideoStartResult

    /**
     * 主控端：设置渲染目标——平台原生图层的指针（macOS 为 CALayer *，Windows 为 HWND，
     * 桌面由 core:engine 的 DesktopVideoLayer 提供）；0 表示摘下图层，接收与解码继续。接收未开始时会先开始。
     * 画面组件出现、消失时调用。可以与 [startVideoReceiver] 并发：最终生效的一定是最后设置的目标。
     *
     * 两者分开是因为“只解码”和“摘下图层”原先共用 0：会话层确认开始时会把画面组件刚挂上的窗口摘掉（Windows 白屏）。
     */
    fun setVideoRenderTarget(renderTarget: Long): VideoStartResult

    fun stopVideoReceiver()

    /**
     * 被控端：开始采集并发送声音（ADR-045），[PeerConfig.audio] 为 true 时才有用；已经在发送时直接返回 STARTED。
     * 可能阻塞几百毫秒，不要在界面线程调用。
     */
    fun startAudioSender(source: AudioSourceKind = AudioSourceKind.SYSTEM): AudioStartResult = AudioStartResult.NOT_SUPPORTED

    fun stopAudioSender() = Unit

    /** 主控端：开始播放收到的声音；没有输出设备时返回 FAILED。 */
    fun startAudioReceiver(output: AudioOutput = AudioOutput.DEVICE): AudioStartResult = AudioStartResult.NOT_SUPPORTED

    fun stopAudioReceiver() = Unit

    /** 声音的统计；连接已关闭时各项为 0。 */
    fun audioStats(): AudioStats = AudioStats()

    /** 视频统计（自会话开始累计），用于“等待首帧”提示与诊断。 */
    fun videoStats(): VideoStats

    /** 编解码细节：谁在编、谁在解、收到多少数据，只供统计显示；连接已关闭时各项为空。 */
    fun videoDetails(): VideoDetails

    /**
     * 主控端：最近 2 秒“呈现时刻（本机时钟）− 采集时刻（被控端时钟）”的分位数（docs/04 §11）；加上时钟偏差才是端到端延迟。
     * 没有样本（对端是旧版本、还没有画面）或连接已关闭时为 null。
     */
    fun videoLatency(): VideoLatency?

    /**
     * 被控端：引擎由主控端的逐包反馈估计的网络状况（docs/04 §4）。对端还没有回反馈（刚连上、不支持的旧版本）、
     * 本端是主控端或连接已关闭时为 null，此时按链路类型假定带宽。
     */
    fun networkState(): NetworkState?

    /** 关闭连接并停止视频；之后不再有任何回调。可以重复调用。 */
    fun close()
}

/** 被控端的声音从哪里来。 */
enum class AudioSourceKind {
    /** 系统正在播放的声音，不包括麦克风。 */
    SYSTEM,

    /** 440 Hz，不需要权限，用于测试。 */
    TONE,
}

/** 主控端把声音放到哪里。 */
enum class AudioOutput {
    DEVICE,

    /** 照常解码，不出声，用于测试。 */
    DISCARD,
}

enum class AudioStartResult {
    STARTED,

    /** 没有系统权限（macOS 的屏幕录制、Android 的录制音频）。 */
    PERMISSION_DENIED,
    NOT_SUPPORTED,

    /** 没有声音设备、对方没有要声音，或内部错误；可以稍后再试。 */
    FAILED,
}

/** [peak] 为上次读取之后放出来的最大音量（0–1）。 */
data class AudioStats(
    val packetsSent: Long = 0,
    val packetsReceived: Long = 0,
    val packetsLost: Long = 0,
    val framesConcealed: Long = 0,
    val bufferMillis: Int = 0,
    val peak: Double = 0.0,
)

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

    /** 发送二进制消息；通道未打开或连接已关闭返回 false（消息被丢弃）。 */
    fun send(bytes: ByteArray): Boolean

    /** 发送 UTF-8 文本消息（`gorc-control` 的 JSON）。 */
    fun send(text: String): Boolean

    /** 设置监听器；通道已经打开时立即回调一次 [DataChannelListener.onOpen]。 */
    fun setListener(listener: DataChannelListener?)

    /** 停止向监听器投递消息。预协商通道随连接一起关闭，单独关闭一条没有意义。 */
    fun close()
}

/** 数据通道事件，在引擎线程上触发。 */
interface DataChannelListener {
    fun onOpen()

    fun onBinary(bytes: ByteArray)

    fun onText(text: String)

    fun onClosed()
}

/** 被控端视频源。 */
enum class VideoSource {
    /** 主显示器（macOS ScreenCaptureKit），需要“屏幕录制”权限。 */
    SCREEN,

    /** 合成测试画面，不需要权限，用于自检与测试。 */
    TEST_PATTERN,
}

/**
 * 推流的起始参数；会话中由画质控制按档位调整（[RtcPeer.setVideoSenderTarget]，docs/04 §3）。
 * [showCursor]：先把光标画进画面（主控端可能是不会自己画光标的旧版本），收到主控端的 `caps.drawsCursor` 后再关掉。
 */
data class VideoSenderConfig(
    val source: VideoSource = VideoSource.SCREEN,
    val maxLongSide: Int = 1920,
    val fps: Int = 60,
    val bitrateKbps: Int = 12_000,
    val showCursor: Boolean = true,
)

/** 启动视频收发的结果；权限与平台能力是可预期的失败，用返回值表达（docs/05 §3）。 */
enum class VideoStartResult {
    STARTED,

    /** 没有“屏幕录制”等系统权限：引导用户到系统设置开启（[RtcEngine.screenCapturePermission]）。 */
    PERMISSION_DENIED,

    /** 本平台还没有视频实现（ADR-023 先做 macOS）。 */
    NOT_SUPPORTED,

    /** 已在推流、角色不对或引擎内部错误，详见日志。 */
    FAILED,
}

/**
 * 被控端推流状态：[sourceWidth]×[sourceHeight] @ [refreshRate] Hz 为采集显示器的原始参数（合成测试画面为 1920×1080 @ 60），
 * 其余为当前编码参数；改尺寸后在新尺寸的第一帧编码时才更新 [width]、[height]。
 */
data class VideoSenderState(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val refreshRate: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
)

/** 被控端看到的网络状况；[availableKbps] 含重传与包头，编码码率要留余量。 */
data class NetworkState(
    val availableKbps: Int,
    val rttMs: Int,
    /** 0–1，重传之前的丢包率。 */
    val lossRate: Double,
)

/** “呈现 − 采集”的分位数（微秒，未加时钟偏差）与样本数。 */
data class VideoLatency(
    val samples: Int,
    val p50Micros: Long,
    val p95Micros: Long,
)

/** 正在用的编码器或解码器。[hardware] 为 null 表示系统不说明；[name] 为系统或驱动报告的名称，可能为空。 */
data class CodecDetails(
    val hardware: Boolean?,
    val name: String,
)

/** [encoder]、[encodeMicros] 只有被控端推流时有，其余只有主控端接收时有。 */
data class VideoDetails(
    val encoder: CodecDetails? = null,
    /** 最近 2 秒每帧“采集 → 编码完成”的中位数；没有样本为 null。 */
    val encodeMicros: Int? = null,
    val decoder: CodecDetails? = null,
    /** 收到的视频码流累计字节数，不含包头与重传。 */
    val bytesReceived: Long = 0,
)

/** 视频统计；发送端只有 [framesSent]、[keyframesSent]，接收端只有其余字段。 */
data class VideoStats(
    val framesSent: Long = 0,
    val keyframesSent: Long = 0,
    val framesReceived: Long = 0,
    val framesDecoded: Long = 0,
    val framesDropped: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
)

/** 传输层操作失败（如 SDP 无法解析、调用顺序不对）。 */
class RtcException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
