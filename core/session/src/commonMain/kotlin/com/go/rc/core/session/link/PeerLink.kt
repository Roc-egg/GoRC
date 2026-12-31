package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.media.AssumedNetwork
import com.go.rc.core.media.EncoderTarget
import com.go.rc.core.media.NetworkEstimate
import com.go.rc.core.media.QualityController
import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.protocol.CaptureStateKind
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.InputObstacle
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.protocol.realtime.RealtimeFrame
import com.go.rc.core.rtc.AudioOutput
import com.go.rc.core.rtc.AudioSourceKind
import com.go.rc.core.rtc.AudioStartResult
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.IceTransportPolicy
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.PeerRole
import com.go.rc.core.rtc.PeerState
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.RtcException
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoSenderConfig
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.VideoStartResult
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.handshake.SessionRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** 媒体连接的状态，界面据此显示“正在连接”、链路类型、重连或结束。 */
sealed interface LinkState {
    data object Connecting : LinkState

    /** DTLS 指纹已与已认证 SDP 核对一致；[path] 为选中候选对的链路类型，尚未报告时为 null。 */
    data class Connected(
        val path: ConnectionPath?,
    ) : LinkState

    /**
     * 媒体连接中断，正在同一加密会话里重建（docs/01 §7.7、ADR-025）：主控端 [attempt] 为第几次重连（1–5），
     * 被控端在等主控端重连，[attempt] 为 0。
     */
    data class Reconnecting(
        val attempt: Int,
    ) : LinkState

    data object Closed : LinkState
}

/** 被控端屏幕采集的结果，被控提示条据此提示授权。 */
enum class CaptureStatus {
    NOT_STARTED,
    STREAMING,

    /**
     * 没有“屏幕录制”等系统权限：已弹出系统授权。Android 允许后自动开始推流；macOS 通常要重启应用。
     */
    PERMISSION_REQUIRED,

    /** 本平台还没有视频实现（ADR-023 先做 macOS）。 */
    UNSUPPORTED,

    /** 没能启动（多半是没有亮着的显示器）；每隔几秒自动再试，好了就变成 [STREAMING]。 */
    FAILED,
}

/**
 * 主控端界面当前用的媒体连接：重连后换成新的 [peer]（画面组件把图层交给它）与 [input]（会话只有查看权限时为 null）。
 * [generation] 从 0 起，每重建一次加 1。
 */
class LinkConnection(
    val peer: RtcPeer,
    val input: InputSender?,
    val generation: Int,
)

/**
 * 加密会话之上的 WebRTC 连接（docs/03 §6.1、§6.6；ADR-023 P1/P2）：
 *
 * 1. 主控端生成 offer，经 [SecureSession] 加密发给被控端；被控端回 answer；双方候选同样只走加密通道；
 * 2. 连接建立后把 DTLS 实际出示的证书指纹与已认证 SDP 中的 `a=fingerprint` 比对，不一致按
 *    [CloseReason.SECURITY_VIOLATION] 中止（不自动重试）；
 * 3. 被控端创建连接后立即开始采集推流（视频轨打开时引擎自动补关键帧），主控端核对指纹后开始解码，
 *    画面组件出现时再把平台图层交给引擎；
 * 4. 会话授予 control 权限时，主控端经 [input] 发送键鼠，被控端注入本机（ADR-023 P3）。授权只在被控端检查：
 *    没有授予时被控端根本不接收输入通道上的数据（docs/03 §8）。
 * 5. `gorc-control` 打开后双方各发一次 `caps`；主控端发 `quality`（档位、帧率上限、编码偏好，切换时再发），
 *    被控端按档位、链路类型与推流状态算出编码目标（docs/04 §3）下发给引擎，并回 `video-state`（[remoteVideo]）。
 * 6. 会话授予 clipboard 权限且宿主提供了剪贴板时，经 `gorc-aux` 双向同步剪贴板的文字与图片（[ClipboardSync]）。
 * 7. 多显示器（docs/04 §7）：被控端发 `displays`（显示器变化时再发），主控端 [selectDisplay] 后被控端改采集的显示器，
 *    输入坐标映射到同一块，再按新显示器的尺寸重算编码目标。
 * 8. 光标分离（docs/04 §7）：主控端在 `caps.drawsCursor` 里声明自己绘制光标后，被控端不再把光标画进画面，改为约 60 次/秒
 *    经 `gorc-cursor` 发位置、形状变化时经 `gorc-aux` 发形状；主控端得到 [remoteCursor]。
 * 9. 延迟统计（docs/04 §11）：主控端每 2 秒经 `gorc-control` 做一次时钟对齐（clock-ping/pong），与引擎记下的
 *    “呈现 − 采集”合成端到端延迟（[latency]）。
 * 10. 断线重连（docs/01 §7.7、ADR-025）：建立过的媒体连接中断（失败，或断开超过 3 秒）时，主控端在同一加密会话里
 *    重建一条新的 WebRTC 连接（新的 offer/answer 与候选都带 generation，DTLS 指纹照常核对），最多 5 次，
 *    间隔 1/2/4/8/8 秒；被控端收到更新一代的 offer 就换上新连接，等不到（30 秒）则结束会话。被控端不需要再次确认：
 *    对方还是同一个已认证的会话对端。画质偏好、所看的显示器、剪贴板状态跨连接保留。
 *
 * 11. 走中继时继续试直连（ADR-033）：主控端隔一段时间并行建一条不带 TURN 的连接，原来的照常使用；建成后等操作停顿一下，
 *    在新连接上发 `switch-link`，两端把输入与推流移过去，界面等新连接解出第一帧才换，看不到中断。
 *
 * 12. 会话授予 file 权限且宿主能读写文件时，主控端经 `gorc-file` 浏览对方的文件夹、双向传文件（[files]，ADR-041），跨连接续传。
 *
 * 13. 会话授予 audio 权限时，offer 里多一条 Opus 音频轨；主控端用 `audio` 控制消息说要不要，被控端据此开始、停止采集
 *    （[AudioSharing]，ADR-045），并用 `audio-state` 说明情况（[remoteAudio]）。
 *
 * 引擎回调都在引擎线程上，只把事件投进 [events]，由一个协程按顺序处理：既不阻塞引擎线程，
 * 也保证候选在 offer/answer 之后发出、关闭连接不发生在回调里。来自旧连接的事件按 generation 丢弃。
 * 会话结束（任一方 bye、篡改、本方断开、重连失败）时关闭连接。
 */
@OptIn(ExperimentalAtomicApi::class)
class PeerLink(
    private val secure: SecureSession,
    private val engine: RtcEngine,
    private val iceServers: List<IceServerConfig>,
    /** 只在该地址上收集主机候选，仅供诊断（如本机多开时绕开 TUN 代理）；正式会话为 null。 */
    private val bindAddress: String?,
    private val scope: CoroutineScope,
    private val videoSource: VideoSource = VideoSource.SCREEN,
    /** 被控端注入输入的实现；默认用引擎的系统注入，测试换成记录事件的假实现（不弹系统授权、不动真实键鼠）。 */
    private val inputInjector: InputInjector? = engine.inputInjector,
    /** 本机平台与（主控端的）屏幕刷新率，经 `caps` 告诉对方。 */
    private val local: LocalCapabilities,
    /** 本机剪贴板；宿主不支持时为 null，此时不同步剪贴板。 */
    private val clipboard: ClipboardAccess? = null,
    /** 被控端读取本机光标；默认用引擎的实现，测试换成假实现。 */
    private val cursorReader: CursorReader? = engine.cursorReader,
    /** 走中继时再试直连的节奏；测试缩短。 */
    private val directRetry: DirectRetryTiming = DirectRetryTiming(),
    /** 被控端的隐私屏；本机不能提供时为 null，主控端就不显示临时开关。 */
    private val privacy: PrivacyControl? = null,
    /** 浏览与收发文件时的读写（ADR-041）；宿主还没有实现时为 null，此时不能传文件。 */
    fileStore: FileStore? = null,
    /** 强制中继（docs/02 §5.2）：只走 TURN，也不在后台试直连，不让对方看到本机地址。[iceServers] 里要有 TURN。 */
    private val relayOnly: Boolean = false,
    /** 被控端的声音从哪里来；测试用合成的，不采集系统声音。 */
    audioSource: AudioSourceKind = AudioSourceKind.SYSTEM,
    /** 主控端把声音放到哪里；测试只解码不出声。 */
    private val audioOutput: AudioOutput = AudioOutput.DEVICE,
) {
    private val log = Logger("link")
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val role = secure.role
    private val mutableState = MutableStateFlow<LinkState>(LinkState.Connecting)
    private val mutableCapture = MutableStateFlow(CaptureStatus.NOT_STARTED)

    val state: StateFlow<LinkState> = mutableState.asStateFlow()

    /** 被控端的采集状态；主控端始终为 [CaptureStatus.NOT_STARTED]。 */
    val capture: StateFlow<CaptureStatus> = mutableCapture.asStateFlow()

    private val mutableInput = MutableStateFlow(InputStatus.NOT_GRANTED)

    /** 被控端的输入注入状态；主控端始终为 [InputStatus.NOT_GRANTED]。 */
    val inputStatus: StateFlow<InputStatus> = mutableInput.asStateFlow()

    private val controlGranted = SessionPermission.CONTROL_INPUT in secure.granted

    /** 只传文件的会话没有画面（ADR-042）：被控端不采集，也不报告显示器；主控端不解码。 */
    private val viewGranted = SessionPermission.VIEW_SCREEN in secure.granted

    private val mutableRemoteVideo = MutableStateFlow<ControlMessage.VideoState?>(null)

    /** 主控端：被控端最近一次报告的编码参数（统计浮层）；被控端始终为 null。 */
    val remoteVideo: StateFlow<ControlMessage.VideoState?> = mutableRemoteVideo.asStateFlow()

    private val mutableRemoteStats = MutableStateFlow<ControlMessage.StreamStats?>(null)

    /** 主控端：被控端每秒报告的推流情况（统计浮层）；对方是旧版本、本机是被控端时为 null。 */
    val remoteStats: StateFlow<ControlMessage.StreamStats?> = mutableRemoteStats.asStateFlow()

    private val mutableRemoteObstacle = MutableStateFlow(InputObstacle.NONE)

    /** 主控端：被控端的系统眼下为什么不接受键鼠；对方是旧版本、本机是被控端时一直是 NONE。 */
    val remoteObstacle: StateFlow<InputObstacle> = mutableRemoteObstacle.asStateFlow()

    private val mutableRemoteCapture = MutableStateFlow<CaptureStateKind?>(null)

    /**
     * 主控端：被控端报告的屏幕采集状态（`capture-state`）；不是 STREAMING 时画面区说明原因，不只是黑屏。
     * 还没收到（对方是旧版本、控制通道还没打开）或本机是被控端时为 null。
     */
    val remoteCapture: StateFlow<CaptureStateKind?> = mutableRemoteCapture.asStateFlow()

    private val mutableRemoteDisplays = MutableStateFlow<ControlMessage.DisplayList?>(null)

    /** 主控端：被控端的显示器与正在看的那块（工具栏的显示器切换）；被控端始终为 null。 */
    val remoteDisplays: StateFlow<ControlMessage.DisplayList?> = mutableRemoteDisplays.asStateFlow()

    private val mutableRemotePrivacy = MutableStateFlow<ControlMessage.PrivacyState?>(null)

    /** 主控端：对方的隐私屏；对方不能提供、是旧版本，或本机是被控端时为 null。 */
    val remotePrivacy: StateFlow<ControlMessage.PrivacyState?> = mutableRemotePrivacy.asStateFlow()

    private val mutableRemoteCursor = MutableStateFlow<RemoteCursor?>(null)

    /** 主控端：被控端的光标（本地绘制用）；对方还没发光标位置（没有声明 drawsCursor 或旧版本）、或本机是被控端时为 null。 */
    val remoteCursor: StateFlow<RemoteCursor?> = mutableRemoteCursor.asStateFlow()

    private val audioGranted = SessionPermission.AUDIO in secure.granted && viewGranted
    private val mutableRemoteAudio = MutableStateFlow<AudioStateKind?>(null)

    /** 主控端：对方采集声音的情况；没有授予、对方是旧版本，或本机是被控端时为 null，界面不显示喇叭。 */
    val remoteAudio: StateFlow<AudioStateKind?> = mutableRemoteAudio.asStateFlow()

    /** 被控端：按主控端的要求采集声音；没有授予时为 null。 */
    private val audioSharing: AudioSharing? = if (audioGranted && role == SessionRole.CONTROLLED) AudioSharing(audioSource) else null

    /** 被控端：声音采集的情况；主控端没有问过、没有授予时为 null。 */
    val sharingAudio: StateFlow<AudioStateKind?> = audioSharing?.state ?: MutableStateFlow(null)

    /** 主控端：用户要不要听（只在事件循环里写）。 */
    private var audioOn = false

    private val clipboardActive = AtomicBoolean(true)
    private val clipboardGranted = clipboard != null && SessionPermission.CLIPBOARD in secure.granted

    /** 剪贴板同步：只有会话授予 clipboard 且宿主提供了剪贴板时才存在（授权在被控端执行：没授予就不接收）。跨连接保留。 */
    private val clipboardSync: ClipboardSync? = clipboard?.takeIf { clipboardGranted }?.let { ClipboardSync(it, engine::clockMicros) }

    /** 告诉对方本机收不收剪贴板图片（ADR-043）。 */
    private val clipboardImages = clipboardSync != null && clipboard?.acceptsImages == true

    /** 文件收发；没有授予 file 权限或宿主不支持时为 null，此时根本不收这条通道（授权在被控端执行）。跨连接保留。 */
    val files: FileTransfers? =
        fileStore?.takeIf { SessionPermission.FILE_TRANSFER in secure.granted }?.let {
            FileTransfers(it, controller = role == SessionRole.CONTROLLER)
        }

    /** 经剪贴板收发文件（ADR-044）：要同时授予剪贴板与文件，本机也得是桌面系统。 */
    private val copies: LocalCopies? =
        fileStore?.clipboard?.takeIf { clipboardSync != null && files != null && clipboard?.acceptsFiles == true }?.let { store ->
            clipboardSync?.let { LocalCopies(it, store) }
        }

    init {
        files?.clipboard = copies
    }

    /** 主控端：复制粘贴文件；用不了时为 null。 */
    val clipboardFiles: ClipboardFiles? =
        files?.takeIf { copies != null && role == SessionRole.CONTROLLER }?.let {
            ClipboardFiles(it, paste = { keys -> input?.paste(keys) == true }, secure.peer.platform)
        }

    /** 被控端：主控端要知道剪贴板里什么时候有了文件。 */
    private var peerPastesFiles = false

    /** 主控端发 caps 时声明的光标绘制方式：桌面只在操控时用本机光标代替远端光标。 */
    private val drawsCursor =
        when (local.cursor) {
            CursorDrawing.NONE -> false
            CursorDrawing.WHILE_CONTROLLING -> controlGranted
            CursorDrawing.ALWAYS -> true
        }

    // 以下会话级状态只在事件循环里读写（clockSync 的结果可以从任意线程读）。
    private val clockSync = ClockSync()

    private val started = TimeSource.Monotonic.markNow()

    /** 主控端：要发给对方的画质偏好；被控端：对方最近一次发来的。 */
    private var quality: ControlMessage.SetQuality? = null
    private var viewerRefreshRate: Int? = null

    /** 被控端：本机显示器（引擎给出的顺序）与正在采集的那块（0 为主显示器）。 */
    private var displays: List<DisplayDescriptor> = emptyList()
    private var activeDisplayId = 0L
    private val cursorWanted = MutableStateFlow(false)

    /** 曾经建立过媒体连接：第一次就建不起来时直接失败，不重连。 */
    private var everConnected = false
    private var reconnectAttempts = 0

    /** 已按“中断”处理过的那一代连接：失败、关闭、断开超时可能先后报告同一次中断。 */
    private var lostGeneration = -1

    /** 事件循环所在的作用域：定时器挂在这里，会话结束时一起取消。 */
    private var loopScope: CoroutineScope? = null
    private var capturePermissionPoll: Job? = null

    /** 用过的最大代数：重连与试直连都从这里往后编号，两者的消息不会混淆。 */
    private var lastGeneration = 0

    /** 走中继时并行建立、还没有换过去的直连（ADR-033）。 */
    private var direct: Connection? = null

    /** 主控端：已经换走、等界面切到新连接后再关的旧连接——上面还留着最后一帧画面。 */
    private var retiring: Connection? = null
    private var directTimer: Job? = null
    private var directAttempts = 0

    /** 主控端：对方在 `caps` 里声明支持换到直连。 */
    private var peerSwitchesLink = false

    private var connection = Connection(0).also { it.attach() }
    private val mutableConnection = MutableStateFlow(connection.exposed())

    /** 当前的媒体连接（主控端界面用：重连后画面组件换到新连接）。 */
    val current: StateFlow<LinkConnection> = mutableConnection.asStateFlow()

    /** 当前连接的 [RtcPeer]；重连后会变，界面应观察 [current]。 */
    val peer: RtcPeer get() = mutableConnection.value.peer

    /** 主控端发送键鼠（当前连接）；会话只有查看权限或本机是被控端时为 null。 */
    val input: InputSender? get() = mutableConnection.value.input

    init {
        scope.launch { run() }
    }

    /**
     * 主控端：控制通道往返与最近 2 秒的端到端延迟（docs/04 §11）。还没有完成一次时钟对齐、或本机是被控端时为 null。
     * 每次调用都读一次引擎统计，统计行每秒调用一次即可；可以从任意线程调用。
     */
    fun latency(): LinkLatency? {
        if (role != SessionRole.CONTROLLER) return null
        val clock = clockSync.best ?: return null
        val video = peer.videoLatency()

        // “呈现 − 采集”加上时钟偏差（被控端 − 本机）才是延迟；时钟对齐有误差，负数按 0 显示。
        fun endToEnd(raw: Long) = ((raw + clock.offsetMicros).coerceAtLeast(0) / 1000.0)
        return LinkLatency(
            roundTripMillis = clock.roundTripMicros / 1000.0,
            endToEndP50Millis = video?.let { endToEnd(it.p50Micros) },
            endToEndP95Millis = video?.let { endToEnd(it.p95Micros) },
        )
    }

    /** 主控端：改看被控端的第 [index] 块显示器（[remoteDisplays] 里的序号）；被控端调用时忽略。可以从任意线程调用。 */
    fun selectDisplay(index: Int) {
        if (role != SessionRole.CONTROLLER) return
        events.trySend(Event.LocalSelectDisplay(index))
    }

    /** 主控端：临时撤掉或重新盖上对方的隐私屏；对方没有在设置里打开时会被忽略。可以从任意线程调用。 */
    fun setPrivacyScreen(on: Boolean) {
        if (role != SessionRole.CONTROLLER) return
        events.trySend(Event.LocalPrivacyScreen(on))
    }

    /**
     * 主控端：切换画质档位、帧率上限或编码偏好（docs/01 §6.3）。控制通道打开前调用的只保留最后一次，打开时发出；
     * 被控端调用时忽略。可以从任意线程调用。
     */
    fun setQuality(
        mode: QualityMode,
        maxFps: Int,
        codec: CodecPreference,
    ) {
        if (role != SessionRole.CONTROLLER) return
        events.trySend(Event.LocalQuality(ControlMessage.SetQuality(mode, maxFps, codec)))
    }

    /** 主控端：要不要对方的声音（ADR-045）：静音、切到别的标签时为 false。被控端调用、没有授予时忽略。可以从任意线程调用。 */
    fun setAudioOn(on: Boolean) {
        if (role != SessionRole.CONTROLLER || !audioGranted) return
        events.trySend(Event.LocalAudio(on))
    }

    /** 同时开着几台设备时，剪贴板只跟正在看的那一台同步（ADR-042）。可以从任意线程调用。 */
    fun setClipboardActive(active: Boolean) = clipboardActive.store(active)

    /**
     * 一代媒体连接：WebRTC 连接与挂在它上面的通道、输入、光标。重连时整体换掉，会话级状态（画质偏好、显示器、
     * 剪贴板）留在 [PeerLink]。回调都带着 [generation] 投进事件队列，旧连接的迟到事件据此丢弃。
     * 除构造与 [exposed] 外只在事件循环里访问。
     */
    private inner class Connection(
        val generation: Int,
        direct: Boolean = false,
    ) {
        val peer: RtcPeer =
            engine.createPeer(
                PeerConfig(
                    iceServers = if (direct) iceServers.withoutRelay() else iceServers,
                    iceTransportPolicy = if (relayOnly) IceTransportPolicy.RELAY_ONLY else IceTransportPolicy.ALL,
                    role = if (role == SessionRole.CONTROLLER) PeerRole.CONTROLLER else PeerRole.CONTROLLED,
                    bindAddress = bindAddress,
                    audio = audioGranted,
                ),
                object : PeerListener {
                    override fun onLocalCandidate(
                        candidate: String,
                        mid: String,
                    ) {
                        events.trySend(Event.LocalCandidate(generation, candidate, mid))
                    }

                    override fun onStateChanged(state: PeerState) {
                        events.trySend(Event.State(generation, state))
                    }

                    override fun onPathChanged(path: ConnectionPath) {
                        events.trySend(Event.Path(generation, path))
                    }
                },
            )

        val control =
            ControlChannel(peer, engine::clockMicros, answersClockPing = role == SessionRole.CONTROLLED) { event ->
                events.trySend(Event.Control(generation, event))
            }
        val aux = AuxLink(peer.openChannel(DataChannelSpec.AUX))
        val fileChannel: RtcDataChannel get() = peer.openChannel(DataChannelSpec.FILE)
        val input: InputSender? = if (role == SessionRole.CONTROLLER && controlGranted) InputSender(peer, clipboardFiles?.guard) else null
        val cursorReceiver: CursorReceiver? =
            if (role == SessionRole.CONTROLLER) CursorReceiver(peer) { events.trySend(Event.CursorFrame(generation, it)) } else null
        val cursorTracker = RemoteCursorTracker()
        var cursorSender: CursorSender? = null
        var receiver: InputReceiver? = null

        /** 已认证的对方 SDP（被控端收到的 offer / 主控端收到的 answer），用于核对 DTLS 指纹。 */
        var remoteSdp: String? = null
        var path: ConnectionPath? = null
        var controlOpen = false
        var appliedTarget: EncoderTarget? = null

        /** 上一次报告推流情况的时刻与当时已发的帧数，用来算这一秒的帧率。 */
        var reportedAt: TimeMark? = null
        var reportedFrames = 0L

        /** 最近一次经 `input-state` 告诉主控端的情况；每代连接都从头报一次，主控端不会留着旧的。 */
        var reportedObstacle: InputObstacle? = null

        /** 最近一次经 `video-state` 告诉主控端的码率。 */
        var reportedKbps = 0
        val quality = QualityController()
        var peerState = PeerState.NEW

        /** DTLS 指纹已核对：之后再到 CONNECTED 是从短暂断开中恢复。 */
        var verified = false

        /** 监听器在交换 SDP 之前设置，通道打开时不会错过 onOpen。 */
        fun attach() {
            control.attach()
            cursorReceiver?.attach()
            // 主控端收光标形状（与剪贴板）；被控端只在授予剪贴板时才收 gorc-aux。
            if (role == SessionRole.CONTROLLER || clipboardSync != null) {
                aux.listen { bytes -> events.trySend(Event.AuxChunk(generation, bytes)) }
            }
            files?.listen(fileChannel, generation)
        }

        /** 停止接收并关闭连接；被控端抬起仍按着的键（重连期间不会卡键），输入在另一条连接上时不抬。 */
        fun close(releaseKeys: Boolean = true) {
            control.detach()
            cursorReceiver?.detach()
            aux.detach()
            if (files != null) fileChannel.setListener(null)
            receiver?.detach(releaseKeys)
            receiver = null
            peer.close()
        }

        fun exposed() = LinkConnection(peer, input, generation)
    }

    private suspend fun run() {
        try {
            coroutineScope {
                loopScope = this
                launch {
                    // 会话结束时 incoming 随之结束（bye、篡改、本方 close 都会走到这里）。
                    secure.incoming.collect { events.send(Event.Remote(it)) }
                    events.send(Event.SessionEnded)
                }
                clipboardSync?.let { sync ->
                    launch {
                        sync.watch(
                            clipboardActive::load,
                            // 会话前复制的文件也能粘贴过去：是用户自己按的粘贴，不是悄悄同步。
                            onStart = { clipboardFiles?.onLocalCopy(it) },
                            onLocal = { events.send(Event.LocalClipboard(it)) },
                        )
                    }
                }
                clipboardFiles?.let { launch { it.run() } }
                audioSharing?.let { sharing ->
                    launch { sharing.run() }
                    launch { sharing.state.collect { if (it != null) events.send(Event.AudioChanged(it)) } }
                }
                files?.start(this)
                files?.bind(connection.fileChannel, connection.generation)
                when (role) {
                    SessionRole.CONTROLLER -> {
                        sendOffer(connection)
                        // 时钟对齐（docs/03 §9.2）：控制通道打开时发第一次，之后每 2 秒一次。
                        launch {
                            while (true) {
                                delay(CLOCK_PING_INTERVAL_MILLIS)
                                events.send(Event.ClockPingTick)
                            }
                        }
                    }

                    SessionRole.CONTROLLED -> {
                        startCapture()
                        startInput()
                        // 主控端声明自己绘制光标后才开始读光标（约 60 次/秒），之前不占用任何资源。
                        launch {
                            cursorWanted.first { it }
                            while (true) {
                                delay(CursorSender.TICK_INTERVAL)
                                events.send(Event.CursorTick)
                            }
                        }
                        // 定期复核编码目标：被控端分辨率改变（换显示模式、桌面复制重开）后按新的原始尺寸重算。
                        launch {
                            while (true) {
                                delay(QUALITY_RECHECK_MILLIS)
                                events.send(Event.QualityRecheck)
                            }
                        }
                        // 隐私屏盖上、撤掉时告诉主控端；通道没打开时不发，打开时会发当前状态。
                        if (privacy != null) launch { privacy.state.collect { events.send(Event.PrivacyChanged) } }
                        // 随带宽估计调整画质（docs/04 §3.5）。
                        launch {
                            while (true) {
                                delay(NETWORK_TICK_MILLIS)
                                events.send(Event.NetworkTick)
                            }
                        }
                        launch {
                            while (true) {
                                delay(STREAM_STATS_MILLIS)
                                events.send(Event.StreamStatsTick)
                            }
                        }
                    }
                }
                for (event in events) {
                    if (!handle(event)) break
                }
                coroutineContext.cancelChildren()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "媒体连接出错，结束会话 ${Redact.sessionId(secure.sessionId)}" }
            secure.abort(CloseReason.NETWORK_FAILED, "connection-failed")
        } finally {
            loopScope = null
            withContext(NonCancellable) {
                val hadReceiver = connection.receiver != null
                closeSpares()
                connection.close()
                // 输入映射是引擎里的全局状态，交还时回到主显示器。
                if (hadReceiver) inputInjector?.setDisplay(0L)
                mutableState.value = LinkState.Closed
            }
        }
    }

    /** 处理一个事件；返回 false 表示连接应结束。来自旧连接（既不是当前这一代、也不是正在试的直连）的事件丢弃。 */
    private suspend fun handle(event: Event): Boolean {
        if (event is Event.FromConnection && event.generation != connection.generation) {
            val attempt = direct?.takeIf { it.generation == event.generation } ?: return true
            return handleDirect(attempt, event)
        }
        when (event) {
            is Event.CaptureRetry -> {
                retryCapture()
            }

            is Event.LocalCandidate -> {
                secure.send(SealedBody.Candidate(event.candidate, event.mid, event.generation))
            }

            is Event.Remote -> {
                onRemote(event.body)
            }

            is Event.Path -> {
                connection.path = event.path
                val current = mutableState.value
                if (current is LinkState.Connected) mutableState.value = current.copy(path = event.path)
                applyQuality()
                // 浏览器的 ICE 会自己从中继换到直连：已经不走中继就不用再试。
                if (event.path == ConnectionPath.RELAY) scheduleDirect() else stopDirect()
            }

            is Event.Control -> {
                when (val control = event.event) {
                    ControlEvent.Opened -> onControlOpened()
                    is ControlEvent.Received -> onControl(control.message)
                    is ControlEvent.Pong -> clockSync.add(control.pong, control.receivedAt)
                }
            }

            is Event.LocalQuality -> {
                quality = event.quality
                if (connection.controlOpen) connection.control.send(event.quality)
            }

            Event.QualityRecheck -> {
                checkDisplays()
                applyQuality()
            }

            Event.NetworkTick -> {
                applyQuality()
            }

            is Event.LocalSelectDisplay -> {
                if (connection.controlOpen) connection.control.send(ControlMessage.SelectDisplay(event.index))
            }

            is Event.LocalAudio -> {
                audioOn = event.on
                if (connection.controlOpen) applyAudio()
            }

            is Event.AudioChanged -> {
                if (connection.controlOpen) connection.control.send(ControlMessage.AudioState(event.state))
            }

            is Event.LocalPrivacyScreen -> {
                if (connection.controlOpen) connection.control.send(ControlMessage.SetPrivacyScreen(event.on))
            }

            Event.PrivacyChanged -> {
                if (connection.controlOpen) privacy?.let { connection.control.send(it.state.value) }
            }

            is Event.LocalClipboard -> {
                onLocalClipboard(event.content)
            }

            is Event.CopiedFiles -> {
                if (connection.controlOpen) connection.control.send(event.message)
            }

            is Event.AuxChunk -> {
                connection.aux.accept(event.bytes)?.let(::onAuxObject)
            }

            is Event.CursorFrame -> {
                if (connection.cursorTracker.onFrame(event.frame)) publishCursor()
            }

            Event.StreamStatsTick -> {
                reportStreamStats()
                reportInputObstacle()
            }

            Event.CursorTick -> {
                connection.cursorSender?.tick(activeDisplayId)
            }

            Event.ClockPingTick -> {
                if (connection.controlOpen) connection.control.send(ControlMessage.ClockPing(engine.clockMicros()))
            }

            is Event.State -> {
                return onState(event.state)
            }

            is Event.LinkLost -> {
                return onLinkLost()
            }

            is Event.Reconnect -> {
                reconnect()
            }

            is Event.ReconnectExpired -> {
                if (connection.peerState != PeerState.CONNECTED) {
                    log.w { "等了 ${RECONNECT_WAIT_MILLIS / 1000} 秒主控端没有重连，结束会话" }
                    secure.abort(CloseReason.NETWORK_FAILED, "connection-failed")
                    return false
                }
            }

            is Event.TryDirect -> {
                directTimer = null
                tryDirect()
            }

            is Event.FirstFrame -> {
                showCurrent()
            }

            is Event.Retire -> {
                closeRetiring()
            }

            // 只对还没有换过去的直连有意义，见 handleDirect。
            is Event.SwitchCheck -> {}

            Event.SessionEnded -> {
                return false
            }
        }
        return true
    }

    private suspend fun onRemote(body: SealedBody) {
        when (body) {
            is SealedBody.Offer -> {
                onOffer(body)
            }

            is SealedBody.Answer -> {
                val target = connectionOf(body.generation)
                if (role != SessionRole.CONTROLLER || target == null || target.remoteSdp != null) {
                    log.w { "忽略多余或过期的 answer" }
                    return
                }
                target.remoteSdp = body.sdp
                guardDirect(target) { target.peer.setRemoteAnswer(body.sdp) }
            }

            is SealedBody.Candidate -> {
                // 空候选表示对方收集结束，引擎不需要；旧连接的候选丢弃。
                val target = connectionOf(body.generation) ?: return
                if (body.candidate.isNotBlank()) guardDirect(target) { target.peer.addRemoteCandidate(body.candidate, body.mid) }
            }

            else -> {
                log.d { "会话中忽略 ${body::class.simpleName}" }
            }
        }
    }

    /**
     * 被控端：同一代的第一个 offer 直接答复；更新一代的 offer 表示主控端在重建连接——换上新连接、重新开始采集与输入，
     * 回到原来看的显示器。旧的或重复的 offer 忽略。
     */
    private suspend fun onOffer(offer: SealedBody.Offer) {
        if (role != SessionRole.CONTROLLED) {
            log.w { "主控端忽略 offer" }
            return
        }
        if (offer.direct) {
            // 强制中继时 caps 里没有声明支持，对方不该来试。
            if (relayOnly) log.w { "强制中继，不试直连" } else answerDirect(offer)
            return
        }
        val current = connection
        when {
            offer.generation == current.generation && current.remoteSdp == null -> {
                answer(current, offer.sdp)
            }

            offer.generation > current.generation -> {
                log.i { "主控端重建媒体连接（第 ${offer.generation} 代）" }
                val next = replaceConnection(offer.generation)
                answer(next, offer.sdp)
                startCapture()
                startInput()
                if (activeDisplayId != 0L && !switchDisplay(activeDisplayId)) activeDisplayId = 0L
            }

            else -> {
                log.w { "忽略多余或过期的 offer" }
            }
        }
    }

    private suspend fun answer(
        target: Connection,
        sdp: String,
    ) {
        target.remoteSdp = sdp
        secure.send(SealedBody.Answer(target.peer.createAnswer(sdp), target.generation))
    }

    private suspend fun sendOffer(target: Connection) {
        secure.send(SealedBody.Offer(target.peer.createOffer(), target.generation))
    }

    /** 关掉当前连接，换上第 [generation] 代的新连接。 */
    private fun replaceConnection(generation: Int): Connection {
        lastGeneration = maxOf(lastGeneration, generation)
        directAttempts = 0 // 断线多半是换了网络，直连重新从最短的间隔试起
        closeSpares()
        connection.close()
        val next = Connection(generation).also { it.attach() }
        connection = next
        clipboardSync?.bind()
        files?.bind(next.fileChannel, next.generation)
        mutableConnection.value = next.exposed()
        return next
    }

    private suspend fun onState(state: PeerState): Boolean {
        val current = connection
        current.peerState = state
        log.i { "对端连接状态 $state（第 ${current.generation} 代）" }
        when (state) {
            PeerState.CONNECTED -> {
                if (current.verified) {
                    // 短暂断开后自己恢复了：等待中的重连到时会看到已连上而作罢；之后再断开仍按新的中断处理。
                    mutableState.value = LinkState.Connected(current.path)
                    reconnectAttempts = 0
                    lostGeneration = -1
                    return true
                }
                if (!fingerprintMatches(current)) {
                    log.w { "DTLS 指纹与已认证 SDP 不一致，按安全违规中止" }
                    secure.abort(CloseReason.SECURITY_VIOLATION, "security-violation")
                    return false
                }
                current.verified = true
                everConnected = true
                reconnectAttempts = 0
                mutableState.value = LinkState.Connected(current.path)
                if (current.generation > 0) log.i { "媒体连接已恢复（第 ${current.generation} 代）" }
                // 主控端先只解码，画面组件挂上图层后引擎直接渲染（只更换渲染目标）。
                if (role == SessionRole.CONTROLLER && viewGranted) {
                    val result = withContext(Dispatchers.Default) { current.peer.startVideoReceiver() }
                    if (result != VideoStartResult.STARTED) log.w { "视频接收未启动：$result" }
                }
            }

            // 短暂断开可能自行恢复（ICE 同意检查恢复）：等一会儿再按中断处理。
            PeerState.DISCONNECTED -> {
                if (current.verified) after(DISCONNECT_GRACE_MILLIS, Event.LinkLost(current.generation))
            }

            PeerState.FAILED, PeerState.CLOSED -> {
                return onLinkLost()
            }

            PeerState.NEW, PeerState.CONNECTING -> {}
        }
        return true
    }

    /**
     * 当前连接中断（失败、关闭、断开超时、重连建不起来）。从没建立过连接时直接结束会话；否则主控端安排下一次重连，
     * 被控端等主控端重连。
     */
    private suspend fun onLinkLost(): Boolean {
        val current = connection
        if (current.peerState == PeerState.CONNECTED || lostGeneration == current.generation) return true
        lostGeneration = current.generation
        if (!everConnected) {
            log.w { "媒体连接建立失败" }
            secure.abort(CloseReason.NETWORK_FAILED, "connection-failed")
            return false
        }
        when (role) {
            SessionRole.CONTROLLER -> {
                reconnectAttempts += 1
                if (reconnectAttempts > RECONNECT_BACKOFF_MILLIS.size) {
                    log.w { "重连 ${RECONNECT_BACKOFF_MILLIS.size} 次都没有成功，结束会话" }
                    secure.abort(CloseReason.NETWORK_FAILED, "connection-failed")
                    return false
                }
                val wait = RECONNECT_BACKOFF_MILLIS[reconnectAttempts - 1]
                mutableState.value = LinkState.Reconnecting(reconnectAttempts)
                log.i { "媒体连接中断，$wait 毫秒后第 $reconnectAttempts 次重连" }
                after(wait, Event.Reconnect(current.generation))
            }

            SessionRole.CONTROLLED -> {
                mutableState.value = LinkState.Reconnecting(0)
                log.i { "媒体连接中断，等待主控端重连" }
                after(RECONNECT_WAIT_MILLIS, Event.ReconnectExpired(current.generation))
            }
        }
        return true
    }

    /** 主控端：按计划重建连接；等待期间旧连接自己恢复了就不重建。新连接 10 秒内建不起来按又一次中断处理。 */
    private suspend fun reconnect() {
        if (connection.peerState == PeerState.CONNECTED) {
            reconnectAttempts = 0
            return
        }
        val next = replaceConnection(lastGeneration + 1)
        sendOffer(next)
        after(CONNECT_TIMEOUT_MILLIS, Event.LinkLost(next.generation))
    }

    // ---- 走中继时继续试直连（ADR-033）----

    private fun connectionOf(generation: Int): Connection? =
        connection.takeIf { it.generation == generation } ?: direct?.takeIf { it.generation == generation }

    /** 试直连只是锦上添花：[target] 是它时出错就放弃这一次，不影响正在用的连接。 */
    private suspend fun guardDirect(
        target: Connection,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: RtcException) {
            if (target !== direct) throw e
            log.w(e) { "试直连出错（第 ${target.generation} 代）" }
            dropDirect()
        }
    }

    /** 主控端：正在走中继、对方也支持时，安排下一次尝试；已经安排或正在试就不重复。 */
    private fun scheduleDirect() {
        if (relayOnly || role != SessionRole.CONTROLLER || !peerSwitchesLink || connection.path != ConnectionPath.RELAY) return
        if (direct != null || directTimer != null) return
        val generation = connection.generation
        directTimer =
            loopScope?.launch {
                delay(directRetry.delayAfter(directAttempts))
                events.send(Event.TryDirect(generation))
            }
    }

    private suspend fun tryDirect() {
        if (connection.path != ConnectionPath.RELAY) return
        // 对方还没有在推流（等用户允许共享屏幕）时换过去会重新申请一次权限，等有画面了再试。
        if (connection.peerState != PeerState.CONNECTED || mutableRemoteCapture.value != CaptureStateKind.STREAMING) {
            scheduleDirect()
            return
        }
        directAttempts += 1
        val attempt = openDirect(lastGeneration + 1) ?: return
        log.i { "走中继，第 $directAttempts 次试直连（第 ${attempt.generation} 代）" }
        guardDirect(attempt) { secure.send(SealedBody.Offer(attempt.peer.createOffer(), attempt.generation, direct = true)) }
    }

    /** 被控端：并行答复，不动正在用的连接；同一时间只留最新的一次尝试。 */
    private suspend fun answerDirect(offer: SealedBody.Offer) {
        if (offer.generation <= lastGeneration) {
            log.w { "忽略多余或过期的 offer" }
            return
        }
        val attempt = openDirect(offer.generation) ?: return
        guardDirect(attempt) { answer(attempt, offer.sdp) }
    }

    private fun openDirect(generation: Int): Connection? {
        direct?.close(releaseKeys = false)
        direct = null
        lastGeneration = generation
        val attempt =
            try {
                Connection(generation, direct = true).also { it.attach() }
            } catch (e: RtcException) {
                log.w(e) { "无法创建直连" }
                scheduleDirect()
                return null
            }
        direct = attempt
        after(directRetry.attemptMillis, Event.LinkLost(generation))
        return attempt
    }

    /** 正在试的直连上的事件；换过去之后它就是当前连接，走 [handle]。 */
    private suspend fun handleDirect(
        attempt: Connection,
        event: Event.FromConnection,
    ): Boolean {
        when (event) {
            is Event.LocalCandidate -> {
                secure.send(SealedBody.Candidate(event.candidate, event.mid, event.generation))
            }

            is Event.Path -> {
                attempt.path = event.path
            }

            is Event.State -> {
                attempt.peerState = event.state
                when (event.state) {
                    PeerState.CONNECTED -> {
                        return verifyDirect(attempt)
                    }

                    PeerState.DISCONNECTED, PeerState.FAILED, PeerState.CLOSED -> {
                        dropDirect()
                    }

                    PeerState.NEW, PeerState.CONNECTING -> {}
                }
            }

            is Event.Control -> {
                val control = event.event
                if (control is ControlEvent.Opened) {
                    attempt.controlOpen = true
                    if (role == SessionRole.CONTROLLER) events.send(Event.SwitchCheck(attempt.generation))
                } else if (role == SessionRole.CONTROLLED && (control as? ControlEvent.Received)?.message == ControlMessage.SwitchLink) {
                    if (!attempt.verified && !verifyDirect(attempt)) return false
                    followSwitch(attempt)
                }
            }

            is Event.SwitchCheck -> {
                switchWhenQuiet(attempt)
            }

            is Event.LinkLost -> {
                if (!attempt.verified) dropDirect()
            }

            else -> {}
        }
        return true
    }

    /** 与其他连接一样核对 DTLS 指纹（docs/03 §6.6），不一致按安全违规结束会话。 */
    private suspend fun verifyDirect(attempt: Connection): Boolean {
        if (attempt.verified) return true
        if (!fingerprintMatches(attempt)) {
            log.w { "直连的 DTLS 指纹与已认证 SDP 不一致，按安全违规中止" }
            secure.abort(CloseReason.SECURITY_VIOLATION, "security-violation")
            return false
        }
        attempt.verified = true
        // 主控端换过来时输入先到，可能早于 switch-link：两条通道之间没有先后保证，所以现在就开始接收。
        val injector = inputInjector
        if (role == SessionRole.CONTROLLED && controlGranted && injector != null) {
            attempt.receiver = InputReceiver(injector, attempt.peer).also { it.attach() }
        }
        return true
    }

    /** 主控端：直连已经可用，等操作停顿一下再换；中继已经断了就不用等。 */
    private suspend fun switchWhenQuiet(attempt: Connection) {
        val current = connection
        val quiet =
            current.peerState != PeerState.CONNECTED || (current.input?.quiet != false && current.aux.idle && clipboardSync?.idle != false)
        // 链路类型可能晚一点才报告（浏览器每秒查一次）。
        if (!attempt.verified || attempt.path == null || !quiet) {
            after(SWITCH_CHECK_MILLIS, Event.SwitchCheck(attempt.generation))
            return
        }
        log.i { "直连已通（${attempt.path}），从中继换过去（第 ${attempt.generation} 代）" }
        direct = null
        closeRetiring()
        retiring = current
        makeCurrent(attempt)
        // 画面先留在旧连接的最后一帧，输入立即走新连接。
        mutableConnection.value = LinkConnection(current.peer, attempt.input, attempt.generation)
        if (viewGranted) {
            val result = withContext(Dispatchers.Default) { attempt.peer.startVideoReceiver() }
            if (result != VideoStartResult.STARTED) log.w { "视频接收未启动：$result" }
        }
        attempt.control.send(ControlMessage.SwitchLink)
        onControlOpened()
        loopScope?.launch {
            withTimeoutOrNull(FIRST_FRAME_WAIT_MILLIS) {
                while (viewGranted && attempt.peer.videoStats().framesDecoded == 0L) delay(FIRST_FRAME_POLL_MILLIS)
            }
            events.send(Event.FirstFrame(attempt.generation))
        }
    }

    /** 被控端：主控端已经换到这条直连，采集与光标跟过去。输入已在两条连接上同时接收，不用重新开始。 */
    private suspend fun followSwitch(attempt: Connection) {
        log.i { "主控端从中继换到直连（${attempt.path}，第 ${attempt.generation} 代）" }
        val previous = connection
        direct = null
        makeCurrent(attempt)
        mutableConnection.value = attempt.exposed()
        previous.close(releaseKeys = false)
        startCapture()
        if (activeDisplayId != 0L && !switchDisplay(activeDisplayId)) {
            activeDisplayId = 0L
            if (attempt.receiver != null) inputInjector?.setDisplay(0L)
        }
        onControlOpened()
    }

    private fun makeCurrent(next: Connection) {
        connection = next
        clipboardSync?.bind()
        files?.bind(next.fileChannel, next.generation)
        everConnected = true
        reconnectAttempts = 0
        directAttempts = 0
        mutableState.value = LinkState.Connected(next.path)
    }

    /** 主控端：新连接有画面了（或等得够久），界面换过去；旧连接稍后再关，等界面先把图层摘下来。 */
    private fun showCurrent() {
        if (retiring == null) return
        mutableConnection.value = connection.exposed()
        after(RETIRE_MILLIS, Event.Retire(connection.generation))
    }

    private fun closeRetiring() {
        retiring?.close(releaseKeys = false)
        retiring = null
    }

    /** 放弃这一次尝试；还在走中继就安排下一次。 */
    private fun dropDirect() {
        val attempt = direct ?: return
        log.i { "直连没有成功（第 ${attempt.generation} 代）" }
        direct = null
        attempt.close(releaseKeys = false)
        scheduleDirect()
    }

    private fun stopDirect() {
        directTimer?.cancel()
        directTimer = null
        direct?.close(releaseKeys = false)
        direct = null
    }

    /** 关掉当前连接之外的连接：正在试的直连与等着关的旧连接。 */
    private fun closeSpares() {
        stopDirect()
        closeRetiring()
    }

    /** 稍后把 [event] 投进事件队列；会话结束时随事件循环一起取消。 */
    private fun after(
        millis: Long,
        event: Event,
    ) {
        loopScope?.launch {
            delay(millis)
            events.send(event)
        }
    }

    private fun onControlOpened() {
        val current = connection
        current.controlOpen = true
        when (role) {
            // 编码能力列表在接入 H.265 时填写；目前两端都只有 H.264，由 SDP 协商（docs/04 §9）。
            SessionRole.CONTROLLER -> {
                current.control.send(
                    ControlMessage.Capabilities(
                        local.platform,
                        displayRefreshRate = local.displayRefreshRate,
                        drawsCursor = drawsCursor,
                        files = files != null,
                        clipboardImages = clipboardImages,
                        clipboardFiles = copies != null,
                    ),
                )
                current.control.send(ControlMessage.ClockPing(engine.clockMicros()))
                quality?.let(current.control::send)
                applyAudio()
            }

            SessionRole.CONTROLLED -> {
                if (viewGranted) refreshDisplays()
                val list = displayListMessage(displays, activeDisplayId)
                current.control.send(
                    ControlMessage.Capabilities(
                        local.platform,
                        displays = list.displays,
                        switchesLink = !relayOnly,
                        files = files != null,
                        clipboardImages = clipboardImages,
                        clipboardFiles = copies != null,
                    ),
                )
                if (!viewGranted) return
                current.control.send(list)
                captureStateMessage()?.let(current.control::send)
                privacy?.let { current.control.send(it.state.value) }
            }
        }
    }

    /**
     * 主控端：在当前连接上开始或停止播放，并告诉对方要不要采集。先开自己的再叫对方发，开头的声音不会丢。
     * 换了连接也要叫：新连接上还没有在放，对方也还没有在发。
     */
    private fun applyAudio() {
        if (role != SessionRole.CONTROLLER || !audioGranted) return
        val target = connection
        val on = audioOn
        loopScope?.launch(Dispatchers.Default) {
            if (on) {
                val result = target.peer.startAudioReceiver(audioOutput)
                if (result != AudioStartResult.STARTED) log.w { "本机放不了声音：$result" }
            } else {
                target.peer.stopAudioReceiver()
            }
        }
        target.control.send(ControlMessage.SetAudio(on))
    }

    /** 被控端：重新取显示器列表，变了返回 true。 */
    private fun refreshDisplays(): Boolean {
        val current = mergeDisplayNames(engine.displays(), displays)
        if (current == displays) return false
        displays = current
        return true
    }

    /** 被控端（定期复查时）：显示器插拔、改分辨率后告诉主控端；正在看的那块被拔掉时退回主显示器。 */
    private fun checkDisplays() {
        if (role != SessionRole.CONTROLLED || !viewGranted || !connection.controlOpen || !refreshDisplays()) return
        if (activeDisplayId != 0L && displays.none { it.id == activeDisplayId }) {
            log.i { "正在看的显示器已断开，改看主显示器" }
            switchDisplay(0L)
        }
        connection.control.send(displayListMessage(displays, activeDisplayId))
    }

    /**
     * 被控端：采集与输入映射一起换到 [displayId]（0 为主显示器）。新显示器的尺寸要等采集线程切换后才体现在推流状态里，
     * 稍后复核一次编码目标。
     */
    private fun switchDisplay(displayId: Long): Boolean {
        if (mutableCapture.value == CaptureStatus.STREAMING && !connection.peer.selectVideoSenderDisplay(displayId)) return false
        activeDisplayId = displayId
        if (connection.receiver != null) inputInjector?.setDisplay(displayId)
        after(DISPLAY_SWITCH_RECHECK_MILLIS, Event.QualityRecheck)
        return true
    }

    private fun onControl(message: ControlMessage) {
        if (message is ControlMessage.Capabilities) clipboardSync?.onPeer(message.clipboardImages, connection.aux)
        when {
            role == SessionRole.CONTROLLED && message is ControlMessage.Capabilities -> {
                viewerRefreshRate = message.displayRefreshRate
                applyQuality()
                if (message.drawsCursor && viewGranted) startCursor()
                if (message.files) files?.onPeerReady()
                peerPastesFiles = message.clipboardFiles
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.Capabilities -> {
                peerSwitchesLink = message.switchesLink
                if (message.files) files?.onPeerReady()
                if (message.clipboardFiles) clipboardFiles?.onPeerReady()
                scheduleDirect()
            }

            role == SessionRole.CONTROLLED && message is ControlMessage.SetQuality -> {
                quality = message
                applyQuality()
            }

            role == SessionRole.CONTROLLED && message is ControlMessage.SelectDisplay -> {
                // 选看哪块显示器只影响“看”，仅查看的会话也可以切换（docs/03 §9.2）。
                val display = displays.getOrNull(message.index)
                if (display == null) {
                    log.d { "忽略不存在的显示器序号 ${message.index}" }
                } else if (switchDisplay(display.id)) {
                    log.i { "改看第 ${message.index + 1} 块显示器（${display.width}×${display.height}）" }
                    connection.control.send(displayListMessage(displays, activeDisplayId))
                }
            }

            role == SessionRole.CONTROLLED && message is ControlMessage.SetAudio -> {
                audioSharing?.set(connection.peer, message.on)
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.AudioState -> {
                if (audioGranted) mutableRemoteAudio.value = message.state
            }

            role == SessionRole.CONTROLLED && message is ControlMessage.SetPrivacyScreen -> {
                // 会改变对方屏幕上看得见什么，属于操控；只授予查看时不接受。
                if (controlGranted) privacy?.request(message.on)
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.ClipboardFiles -> {
                val name = message.name.filterNot { it.isISOControl() }.take(MAX_FILE_NAME)
                clipboardFiles?.onRemoteCopy(message.copy(name = name, bytes = message.bytes?.takeIf { it >= 0 }))
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.PrivacyState -> {
                mutableRemotePrivacy.value = message
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.VideoState -> {
                mutableRemoteVideo.value = message
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.StreamStats -> {
                val name = message.encoder?.filterNot { it.isISOControl() }?.take(MAX_ENCODER_NAME)
                mutableRemoteStats.value = message.copy(encoder = name)
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.InputState -> {
                if (mutableRemoteObstacle.value != message.obstacle) log.i { "对方的系统是否接受键鼠：${message.obstacle}" }
                mutableRemoteObstacle.value = message.obstacle
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.CaptureState -> {
                if (mutableRemoteCapture.value != message.state) log.i { "对方的屏幕采集：${message.state}" }
                mutableRemoteCapture.value = message.state
            }

            role == SessionRole.CONTROLLER && message is ControlMessage.DisplayList -> {
                // 对方给的列表只用于显示；过长的截掉，不让对端撑爆工具栏。
                mutableRemoteDisplays.value = message.copy(displays = message.displays.take(MAX_REMOTE_DISPLAYS))
                publishCursor() // 换了显示器，光标形状的缩放跟着变
            }

            else -> {
                log.d { "忽略控制消息 ${message::class.simpleName}" }
            }
        }
    }

    /**
     * 被控端：主控端声明自己绘制光标。采集不再把光标画进画面，开始发光标位置与形状；
     * 本平台读不到光标时保持画进画面（主控端收不到位置就不画，看到的仍是画面里的光标）。
     */
    private fun startCursor() {
        val current = connection
        if (current.cursorSender != null) return
        val reader = cursorReader ?: return
        current.cursorSender = CursorSender(current.peer, reader, current.aux)
        if (mutableCapture.value == CaptureStatus.STREAMING) current.peer.showVideoSenderCursor(false)
        cursorWanted.value = true
        log.i { "主控端本地绘制光标，开始发送光标位置" }
    }

    private fun onLocalClipboard(content: ClipboardContent?) {
        clipboardFiles?.onLocalCopy(content)
        val synced = clipboardSync?.onLocal(content, connection.aux) == true
        if (synced) copies?.forget()
        if (synced || copies == null || !peerPastesFiles) return
        loopScope?.launch { copies.describe(content as? ClipboardContent.Files)?.let { events.send(Event.CopiedFiles(it)) } }
    }

    /** 收到的 gorc-aux 对象按类型分发：光标形状只有主控端处理；剪贴板只在授予时处理（没有 [clipboardSync] 就丢弃）。 */
    private fun onAuxObject(obj: AuxObject) {
        when (obj.kind) {
            AuxKind.CURSOR_SHAPE.code -> {
                if (role == SessionRole.CONTROLLER && connection.cursorTracker.onShape(obj.transferId, obj.data)) publishCursor()
            }

            AuxKind.CLIPBOARD_TEXT.code, AuxKind.CLIPBOARD_IMAGE.code -> {
                clipboardSync?.onRemote(obj)
                clipboardFiles?.onRemoteCopy(null)
            }

            AuxKind.CLIPBOARD_RECEIVED.code -> {
                clipboardSync?.onReceipt(obj.data, connection.aux)
            }
        }
    }

    /** 当前连接还没收到光标位置（刚重连）时保留上一个，不让本机指针闪回默认形状。 */
    private fun publishCursor() {
        val displays = mutableRemoteDisplays.value
        val scale =
            displays
                ?.displays
                ?.getOrNull(displays.active)
                ?.scale
                ?.takeIf { it > 0f } ?: 1f
        connection.cursorTracker.current(scale)?.let { mutableRemoteCursor.value = it }
    }

    /**
     * 被控端：按档位、链路、推流状态与网络状况算编码目标（docs/04 §3），变化时下发引擎并告诉主控端。
     * 需要三者齐备：主控端的画质偏好、链路类型（建链时即报告）、正在推流。用户切换档位时立即按新档位计算；
     * 其余时候每 200 ms 随带宽估计调整，由 [QualityController] 防抖。
     */
    private fun applyQuality() {
        if (role != SessionRole.CONTROLLED || mutableCapture.value != CaptureStatus.STREAMING) return
        val current = connection
        val preference = quality ?: return
        val currentPath = current.path ?: return
        val state = current.peer.videoSenderState() ?: return
        val request = qualityRequest(preference, state, viewerRefreshRate, currentPath) ?: return
        val network =
            current.peer.networkState()?.let { NetworkEstimate(it.availableKbps, it.rttMs, it.lossRate) }
                ?: AssumedNetwork.estimate(currentPath)
        val target = current.quality.update(request, network, started.elapsedNow().inWholeMilliseconds)
        val applied = current.appliedTarget
        val levelChanged = applied == null || target.copy(bitrateKbps = 0) != applied.copy(bitrateKbps = 0)
        // 码率与引擎此刻实际用的比较：估计下降时引擎会自己先压低，不能以为还是上次下发的值。微小的波动不下发。
        if (!levelChanged && !differs(target.bitrateKbps, state.bitrateKbps, BITRATE_TOLERANCE)) return
        if (!current.peer.setVideoSenderTarget(maxOf(target.width, target.height), target.fps, target.bitrateKbps)) return
        current.appliedTarget = target
        if (!levelChanged && !differs(target.bitrateKbps, current.reportedKbps, REPORT_TOLERANCE)) return
        current.reportedKbps = target.bitrateKbps
        if (levelChanged) {
            log.i {
                "画质 ${preference.mode}（$currentPath，可用 ${network.availableKbps} kbps）：" +
                    "${target.width}×${target.height}，${target.fps} fps，${target.bitrateKbps} kbps"
            }
        }
        current.control.send(ControlMessage.VideoState(VideoCodec.H264, target.width, target.height, target.fps, target.bitrateKbps))
    }

    /** 被控端：把这一秒的推流情况告诉主控端。每一代连接的第一次只记下起点。 */
    private fun reportStreamStats() {
        val current = connection
        if (!current.controlOpen || mutableCapture.value != CaptureStatus.STREAMING) return
        val sent = current.peer.videoStats().framesSent
        val elapsed = current.reportedAt?.elapsedNow()?.inWholeMilliseconds
        val frames = sent - current.reportedFrames
        current.reportedAt = TimeSource.Monotonic.markNow()
        current.reportedFrames = sent
        if (elapsed == null || elapsed <= 0) return
        val details = current.peer.videoDetails()
        val network = current.peer.networkState()
        current.control.send(
            ControlMessage.StreamStats(
                encodedFps = ((frames * 1000 + elapsed / 2) / elapsed).toInt().coerceAtLeast(0),
                encodeMicros = details.encodeMicros,
                hardware = details.encoder?.hardware,
                encoder = details.encoder?.name?.ifEmpty { null },
                availableKbps = network?.availableKbps,
                lossPermille = network?.let { (it.lossRate * 1000).roundToInt() },
            ),
        )
    }

    /** 被控端：系统悄悄丢弃注入的键鼠时告诉主控端原因，否则对方只觉得“没反应”，以为是连接的问题。 */
    private fun reportInputObstacle() {
        val current = connection
        val injector = inputInjector?.takeIf { controlGranted } ?: return
        if (!current.controlOpen) return
        val obstacle = injector.obstacle()
        if (obstacle == current.reportedObstacle) return
        current.reportedObstacle = obstacle
        current.control.send(ControlMessage.InputState(obstacle))
    }

    private fun differs(
        a: Int,
        b: Int,
        tolerance: Double,
    ): Boolean = abs(a - b) > maxOf(a, b) * tolerance

    /** docs/03 §6.6 第 3 条：实际出示的证书指纹必须与已认证 SDP 中声明的一致（每一代连接都核对）。 */
    private fun fingerprintMatches(target: Connection): Boolean {
        val expected = target.remoteSdp?.let(::sdpFingerprints).orEmpty()
        val actual = target.peer.remoteFingerprint()?.let(::normalizeFingerprint) ?: return false
        // SDP 可以在会话级与媒体级都写指纹，但必须是同一个；出现多个不同值也按不一致处理。
        return expected.size == 1 && expected.single() == actual
    }

    /**
     * 被控端：开始采集推流。没有权限时弹出系统授权，会话继续（对方看不到画面，经 `capture-state` 得知原因），
     * 之后定时复查，允许后自动开始（Android 每次会话都要允许一次；macOS 多半要重启应用才查得到）。
     * 没能启动（显示器关着、正在切换显示模式）时隔几秒再试，对方不用重连，本机也不用有人去重开应用。
     */
    private suspend fun startCapture() {
        if (!viewGranted) return
        val target = connection.peer
        val before = mutableCapture.value
        val result = withContext(Dispatchers.Default) { target.startVideoSender(VideoSenderConfig(source = videoSource)) }
        mutableCapture.value =
            when (result) {
                VideoStartResult.STARTED -> {
                    CaptureStatus.STREAMING
                }

                VideoStartResult.PERMISSION_DENIED -> {
                    withContext(Dispatchers.Default) { engine.screenCapturePermission(request = true) }
                    awaitCapturePermission()
                    CaptureStatus.PERMISSION_REQUIRED
                }

                VideoStartResult.NOT_SUPPORTED -> {
                    CaptureStatus.UNSUPPORTED
                }

                VideoStartResult.FAILED -> {
                    after(CAPTURE_RETRY_MILLIS, Event.CaptureRetry(connection.generation))
                    CaptureStatus.FAILED
                }
            }
        if (mutableCapture.value != before) log.i { "屏幕采集：${mutableCapture.value}" }
        // 控制通道通常还没打开（打开时会发）；重连时新一代的通道也是打开后再发。已经开着就立即告诉主控端。
        if (connection.controlOpen) captureStateMessage()?.let(connection.control::send)
    }

    private fun awaitCapturePermission() {
        val generation = connection.generation
        capturePermissionPoll?.cancel()
        capturePermissionPoll =
            loopScope?.launch {
                while (engine.screenCapturePermission(request = false) != true) delay(CAPTURE_POLL_MILLIS)
                events.send(Event.CaptureRetry(generation))
            }
    }

    /** 会话中途才开始采集（用户刚允许，或上次没能启动）：补上开始推流时本该做的事（光标、显示器列表、编码目标）。 */
    private suspend fun retryCapture() {
        if (mutableCapture.value != CaptureStatus.PERMISSION_REQUIRED && mutableCapture.value != CaptureStatus.FAILED) return
        startCapture()
        if (mutableCapture.value != CaptureStatus.STREAMING) return
        if (cursorWanted.value) connection.peer.showVideoSenderCursor(false)
        checkDisplays()
        events.send(Event.QualityRecheck)
    }

    /** 被控端：当前采集状态对应的 `capture-state`；还没开始采集时为 null（不发）。 */
    private fun captureStateMessage(): ControlMessage.CaptureState? =
        when (mutableCapture.value) {
            CaptureStatus.NOT_STARTED -> null
            CaptureStatus.STREAMING -> CaptureStateKind.STREAMING
            CaptureStatus.PERMISSION_REQUIRED -> CaptureStateKind.PERMISSION_REQUIRED
            CaptureStatus.UNSUPPORTED -> CaptureStateKind.UNSUPPORTED
            CaptureStatus.FAILED -> CaptureStateKind.FAILED
        }?.let(ControlMessage::CaptureState)

    /**
     * 被控端：会话授予 control 权限时开始接收输入。没有“辅助功能”权限时弹出系统授权并继续接收
     * （未授权期间系统丢弃注入的事件），之后定时复查，授权后无须重启即生效。
     */
    private fun startInput() {
        if (!controlGranted) return
        val injector = inputInjector
        if (injector == null) {
            mutableInput.value = InputStatus.UNSUPPORTED
            log.i { "本平台还不能被控制，只共享画面" }
            return
        }
        connection.receiver = InputReceiver(injector, connection.peer).also { it.attach() }
        // 输入映射是引擎里的全局状态：每次会话（每代连接）从主显示器开始，与采集一致。
        injector.setDisplay(0L)
        if (injector.hasPermission(request = false)) {
            mutableInput.value = InputStatus.READY
        } else if (mutableInput.value != InputStatus.PERMISSION_REQUIRED) {
            injector.hasPermission(request = true)
            mutableInput.value = InputStatus.PERMISSION_REQUIRED
            loopScope?.launch {
                while (!injector.hasPermission(request = false)) delay(PERMISSION_POLL_MILLIS)
                mutableInput.value = InputStatus.READY
                log.i { "输入注入权限已授予" }
            }
        }
        log.i { "输入注入：${mutableInput.value}" }
    }

    private sealed interface Event {
        /** 来自某一代连接的事件：不是当前这一代就丢弃。 */
        sealed interface FromConnection : Event {
            val generation: Int
        }

        class LocalCandidate(
            override val generation: Int,
            val candidate: String,
            val mid: String,
        ) : FromConnection

        class State(
            override val generation: Int,
            val state: PeerState,
        ) : FromConnection

        class Path(
            override val generation: Int,
            val path: ConnectionPath,
        ) : FromConnection

        class Control(
            override val generation: Int,
            val event: ControlEvent,
        ) : FromConnection

        class AuxChunk(
            override val generation: Int,
            val bytes: ByteArray,
        ) : FromConnection

        class CursorFrame(
            override val generation: Int,
            val frame: RealtimeFrame,
        ) : FromConnection

        /** 被控端：再开始一次采集。用户刚允许了，或者上次没能启动、等了一会儿。 */
        class CaptureRetry(
            override val generation: Int,
        ) : FromConnection

        /** 断开超时或重连超时：那一代连接还没连上就按中断处理。 */
        class LinkLost(
            override val generation: Int,
        ) : FromConnection

        /** 主控端：退避时间到，重建连接。 */
        class Reconnect(
            override val generation: Int,
        ) : FromConnection

        /** 被控端：等主控端重连超时。 */
        class ReconnectExpired(
            override val generation: Int,
        ) : FromConnection

        /** 主控端：走中继，该试一次直连了（ADR-033）。 */
        class TryDirect(
            override val generation: Int,
        ) : FromConnection

        /** 主控端：直连已经建好，看看现在能不能换过去。 */
        class SwitchCheck(
            override val generation: Int,
        ) : FromConnection

        /** 主控端：换到的直连已经解出画面。 */
        class FirstFrame(
            override val generation: Int,
        ) : FromConnection

        /** 主控端：界面已经换到新连接，可以关掉旧的。 */
        class Retire(
            override val generation: Int,
        ) : FromConnection

        class Remote(
            val body: SealedBody,
        ) : Event

        class LocalSelectDisplay(
            val index: Int,
        ) : Event

        class LocalQuality(
            val quality: ControlMessage.SetQuality,
        ) : Event

        class LocalPrivacyScreen(
            val on: Boolean,
        ) : Event

        class LocalAudio(
            val on: Boolean,
        ) : Event

        /** 被控端：声音采集开始、停止或出了问题。 */
        class AudioChanged(
            val state: AudioStateKind,
        ) : Event

        data object PrivacyChanged : Event

        data object QualityRecheck : Event

        data object NetworkTick : Event

        class LocalClipboard(
            val content: ClipboardContent?,
        ) : Event

        /** 被控端：剪贴板里的文件算好了大小，可以告诉主控端。 */
        class CopiedFiles(
            val message: ControlMessage.ClipboardFiles,
        ) : Event

        data object CursorTick : Event

        data object StreamStatsTick : Event

        data object ClockPingTick : Event

        data object SessionEnded : Event
    }
}

/** 被控端隐私屏的控制（ADR-034）：开关与内容由本机的设置决定，主控端只能临时撤掉、再盖上。 */
interface PrivacyControl {
    val state: StateFlow<ControlMessage.PrivacyState>

    /** 主控端的临时开关；本机没有在设置里打开时忽略。不阻塞。 */
    fun request(on: Boolean)
}

/** SDP 中全部 `a=fingerprint:` 的值（去重、规范化）。 */
internal fun sdpFingerprints(sdp: String): Set<String> =
    sdp
        .lineSequence()
        .map { it.trim() }
        .filter { it.startsWith(FINGERPRINT_ATTRIBUTE) }
        .map { normalizeFingerprint(it.removePrefix(FINGERPRINT_ATTRIBUTE)) }
        .toSet()

/** `sha-256 AB:CD:…`：哈希名与十六进制都不区分大小写，空白合并为一个空格。 */
internal fun normalizeFingerprint(value: String): String =
    value
        .trim()
        .split(Regex("\\s+"))
        .joinToString(" ")
        .lowercase()

private const val FINGERPRINT_ATTRIBUTE = "a=fingerprint:"

/** 等待用户在系统设置里授权时的复查间隔。 */
private const val PERMISSION_POLL_MILLIS = 2_000L

/** 画质控制器的更新间隔（docs/04 §3.5）。 */
private const val NETWORK_TICK_MILLIS = 200L
private const val STREAM_STATS_MILLIS = 1_000L

/** 对方复制的文件的名字只显示这么长。 */
private const val MAX_FILE_NAME = 255

/** 对方报告的编码器名称只显示这么长。 */
private const val MAX_ENCODER_NAME = 64

/** 码率变化不到这个比例就不下发给编码器；不到 [REPORT_TOLERANCE] 就不告诉主控端（统计里只是参考）。 */
private const val BITRATE_TOLERANCE = 0.05
private const val REPORT_TOLERANCE = 0.15

/** 等用户允许共享屏幕时的复查间隔：允许后应尽快出画面。 */
private const val CAPTURE_POLL_MILLIS = 500L

/** 采集没能启动时隔多久再试。 */
private const val CAPTURE_RETRY_MILLIS = 3_000L

/** 换显示器后多久复核一次编码目标：等采集线程切换完、推流状态更新为新显示器的尺寸。 */
private const val DISPLAY_SWITCH_RECHECK_MILLIS = 500L

/** 主控端最多显示的显示器数量。 */
private const val MAX_REMOTE_DISPLAYS = 16

/** 被控端复核编码目标的间隔；目标没变时不做任何事。 */
private const val QUALITY_RECHECK_MILLIS = 2_000L

/** 时钟对齐的间隔（docs/03 §9.2）。 */
private const val CLOCK_PING_INTERVAL_MILLIS = 2_000L

/** 连接断开（ICE 同意检查失败）后等它自己恢复的时间，超过才重连（docs/01 §7.7）。 */
private const val DISCONNECT_GRACE_MILLIS = 3_000L

/** 主控端第 n 次重连前的等待（docs/02 §5.2：最多 5 次，间隔 1/2/4/8/8 秒）。 */
private val RECONNECT_BACKOFF_MILLIS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L)

/** 一次重连建立连接的时限：超过按又一次中断处理。 */
private const val CONNECT_TIMEOUT_MILLIS = 10_000L

/** 直连建好后，每隔多久看一次操作有没有停顿。 */
private const val SWITCH_CHECK_MILLIS = 100L

/** 换到直连后等第一帧的时限：超过也换界面，此时旧连接上已经没有新画面了。 */
private const val FIRST_FRAME_WAIT_MILLIS = 2_000L
private const val FIRST_FRAME_POLL_MILLIS = 30L

/** 界面换到新连接后，旧连接留多久再关。 */
private const val RETIRE_MILLIS = 500L

/** 被控端等主控端重连的时限：主控端两次尝试之间最长约 18 秒（等 8 秒 + 建连 10 秒）。 */
private const val RECONNECT_WAIT_MILLIS = 30_000L
