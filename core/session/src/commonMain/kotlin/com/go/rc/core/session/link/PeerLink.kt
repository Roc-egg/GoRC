package com.go.rc.core.session.link

import com.go.rc.core.log.Logger
import com.go.rc.core.log.Redact
import com.go.rc.core.media.EncoderTarget
import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.VideoCodec
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.protocol.chunked.AuxKind
import com.go.rc.core.protocol.chunked.AuxObject
import com.go.rc.core.protocol.realtime.RealtimeFrame
import com.go.rc.core.rtc.CursorReader
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.InputInjector
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.PeerRole
import com.go.rc.core.rtc.PeerState
import com.go.rc.core.rtc.RtcEngine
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

/** 媒体连接的状态，界面据此显示“正在连接”、链路类型或结束。 */
sealed interface LinkState {
    data object Connecting : LinkState

    /** DTLS 指纹已与已认证 SDP 核对一致；[path] 为选中候选对的链路类型，尚未报告时为 null。 */
    data class Connected(
        val path: ConnectionPath?,
    ) : LinkState

    data object Closed : LinkState
}

/** 被控端屏幕采集的结果，被控提示条据此提示授权。 */
enum class CaptureStatus {
    NOT_STARTED,
    STREAMING,

    /** 没有“屏幕录制”等系统权限：已弹出系统授权，用户允许后通常要重启应用。 */
    PERMISSION_REQUIRED,

    /** 本平台还没有视频实现（ADR-023 先做 macOS）。 */
    UNSUPPORTED,
    FAILED,
}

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
 * 6. 会话授予 clipboard 权限且宿主提供了剪贴板时，经 `gorc-aux` 双向同步文本剪贴板（[ClipboardSync]）。
 * 7. 多显示器（docs/04 §7）：被控端发 `displays`（显示器变化时再发），主控端 [selectDisplay] 后被控端改采集的显示器，
 *    输入坐标映射到同一块，再按新显示器的尺寸重算编码目标。
 * 8. 光标分离（docs/04 §7）：主控端在 `caps.drawsCursor` 里声明自己绘制光标后，被控端不再把光标画进画面，改为约 60 次/秒
 *    经 `gorc-cursor` 发位置、形状变化时经 `gorc-aux` 发形状；主控端得到 [remoteCursor]。
 * 9. 延迟统计（docs/04 §11）：主控端每 2 秒经 `gorc-control` 做一次时钟对齐（clock-ping/pong），与引擎记下的
 *    “呈现 − 采集”合成端到端延迟（[latency]）。
 *
 * 引擎回调都在引擎线程上，只把事件投进 [events]，由一个协程按顺序处理：既不阻塞引擎线程，
 * 也保证候选在 offer/answer 之后发出、关闭连接不发生在回调里。会话结束（任一方 bye、篡改、本方断开）时关闭连接。
 */
class PeerLink(
    private val secure: SecureSession,
    private val engine: RtcEngine,
    iceServers: List<IceServerConfig>,
    /** 只在该地址上收集主机候选，仅供诊断（如本机多开时绕开 TUN 代理）；正式会话为 null。 */
    bindAddress: String?,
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
) {
    private val log = Logger("link")
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow<LinkState>(LinkState.Connecting)
    private val mutableCapture = MutableStateFlow(CaptureStatus.NOT_STARTED)

    val state: StateFlow<LinkState> = mutableState.asStateFlow()

    /** 被控端的采集状态；主控端始终为 [CaptureStatus.NOT_STARTED]。 */
    val capture: StateFlow<CaptureStatus> = mutableCapture.asStateFlow()

    private val mutableInput = MutableStateFlow(InputStatus.NOT_GRANTED)

    /** 被控端的输入注入状态；主控端始终为 [InputStatus.NOT_GRANTED]。 */
    val inputStatus: StateFlow<InputStatus> = mutableInput.asStateFlow()

    private val controlGranted = SessionPermission.CONTROL_INPUT in secure.granted
    private var receiver: InputReceiver? = null

    private val mutableRemoteVideo = MutableStateFlow<ControlMessage.VideoState?>(null)

    /** 主控端：被控端最近一次报告的编码参数（统计浮层）；被控端始终为 null。 */
    val remoteVideo: StateFlow<ControlMessage.VideoState?> = mutableRemoteVideo.asStateFlow()

    private val mutableRemoteDisplays = MutableStateFlow<ControlMessage.DisplayList?>(null)

    /** 主控端：被控端的显示器与正在看的那块（工具栏的显示器切换）；被控端始终为 null。 */
    val remoteDisplays: StateFlow<ControlMessage.DisplayList?> = mutableRemoteDisplays.asStateFlow()

    private val mutableRemoteCursor = MutableStateFlow<RemoteCursor?>(null)

    /** 主控端：被控端的光标（本地绘制用）；对方还没发光标位置（没有声明 drawsCursor 或旧版本）、或本机是被控端时为 null。 */
    val remoteCursor: StateFlow<RemoteCursor?> = mutableRemoteCursor.asStateFlow()

    val peer: RtcPeer =
        engine.createPeer(
            PeerConfig(
                iceServers = iceServers,
                role = if (secure.role == SessionRole.CONTROLLER) PeerRole.CONTROLLER else PeerRole.CONTROLLED,
                bindAddress = bindAddress,
            ),
            object : PeerListener {
                override fun onLocalCandidate(
                    candidate: String,
                    mid: String,
                ) {
                    events.trySend(Event.LocalCandidate(candidate, mid))
                }

                override fun onStateChanged(state: PeerState) {
                    events.trySend(Event.State(state))
                }

                override fun onPathChanged(path: ConnectionPath) {
                    events.trySend(Event.Path(path))
                }
            },
        )

    /** 主控端发送键鼠；会话只有查看权限或本机是被控端时为 null。 */
    val input: InputSender? = if (secure.role == SessionRole.CONTROLLER && controlGranted) InputSender(peer) else null

    /** 已认证的对方 SDP（被控端收到的 offer / 主控端收到的 answer），用于核对 DTLS 指纹。 */
    private var remoteSdp: String? = null
    private var path: ConnectionPath? = null

    // 以下控制通道状态只在 run 的事件循环里读写。
    private val control =
        ControlChannel(peer, engine::clockMicros, answersClockPing = secure.role == SessionRole.CONTROLLED) { event ->
            events.trySend(
                when (event) {
                    ControlEvent.Opened -> Event.ControlOpened
                    is ControlEvent.Received -> Event.ControlReceived(event.message)
                    is ControlEvent.Pong -> Event.ClockPong(event.pong, event.receivedAt)
                },
            )
        }
    private val clockSync = ClockSync()
    private var controlOpen = false

    /** 主控端：要发给对方的画质偏好；被控端：对方最近一次发来的。 */
    private var quality: ControlMessage.SetQuality? = null
    private var viewerRefreshRate: Int? = null
    private var appliedTarget: EncoderTarget? = null

    /** 被控端：本机显示器（引擎给出的顺序）与正在采集的那块（0 为主显示器）。 */
    private var displays: List<DisplayDescriptor> = emptyList()
    private var activeDisplayId = 0L

    private val clipboardGranted = clipboard != null && SessionPermission.CLIPBOARD in secure.granted

    /** `gorc-aux`：剪贴板与光标形状共用；对象上限按会不会收剪贴板定。 */
    private val aux = AuxLink(peer, if (clipboardGranted) ClipboardSync.MAX_TEXT_BYTES else CURSOR_SHAPE_MAX_BYTES)

    /** 剪贴板同步：只有会话授予 clipboard 且宿主提供了剪贴板时才存在（授权在被控端执行：没授予就不接收）。 */
    private val clipboardSync: ClipboardSync? = clipboard?.takeIf { clipboardGranted }?.let { ClipboardSync(aux, it) }

    /** 主控端发 caps 时声明的光标绘制方式：桌面只在操控时用本机光标代替远端光标。 */
    private val drawsCursor =
        when (local.cursor) {
            CursorDrawing.NONE -> false
            CursorDrawing.WHILE_CONTROLLING -> controlGranted
            CursorDrawing.ALWAYS -> true
        }

    // 光标：主控端收位置与形状，被控端在主控端声明 drawsCursor 后发（只在事件循环里读写）。
    private val cursorReceiver: CursorReceiver? =
        if (secure.role == SessionRole.CONTROLLER) CursorReceiver(peer) { events.trySend(Event.CursorFrame(it)) } else null
    private val cursorTracker = RemoteCursorTracker()
    private var cursorSender: CursorSender? = null
    private val cursorWanted = MutableStateFlow(false)

    init {
        // 监听器在交换 SDP 之前设置，通道打开时不会错过 onOpen。
        control.attach()
        cursorReceiver?.attach()
        // 主控端收光标形状（与剪贴板）；被控端只在授予剪贴板时才收 gorc-aux。
        if (secure.role == SessionRole.CONTROLLER || clipboardSync != null) {
            aux.listen { bytes -> events.trySend(Event.AuxChunk(bytes)) }
        }
        scope.launch { run() }
    }

    /**
     * 主控端：控制通道往返与最近 2 秒的端到端延迟（docs/04 §11）。还没有完成一次时钟对齐、或本机是被控端时为 null。
     * 每次调用都读一次引擎统计，统计行每秒调用一次即可；可以从任意线程调用。
     */
    fun latency(): LinkLatency? {
        if (secure.role != SessionRole.CONTROLLER) return null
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
        if (secure.role != SessionRole.CONTROLLER) return
        events.trySend(Event.LocalSelectDisplay(index))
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
        if (secure.role != SessionRole.CONTROLLER) return
        events.trySend(Event.LocalQuality(ControlMessage.SetQuality(mode, maxFps, codec)))
    }

    private suspend fun run() {
        try {
            coroutineScope {
                launch {
                    // 会话结束时 incoming 随之结束（bye、篡改、本方 close 都会走到这里）。
                    secure.incoming.collect { events.send(Event.Remote(it)) }
                    events.send(Event.SessionEnded)
                }
                if (clipboard != null && clipboardSync != null) launch { pollClipboard(clipboard) }
                when (secure.role) {
                    SessionRole.CONTROLLER -> {
                        secure.send(SealedBody.Offer(peer.createOffer()))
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
            withContext(NonCancellable) {
                control.detach()
                cursorReceiver?.detach()
                aux.detach()
                receiver?.let {
                    it.detach()
                    // 输入映射是引擎里的全局状态，交还时回到主显示器。
                    inputInjector?.setDisplay(0L)
                }
                peer.close()
                mutableState.value = LinkState.Closed
            }
        }
    }

    /** 处理一个事件；返回 false 表示连接应结束。 */
    private suspend fun handle(event: Event): Boolean {
        when (event) {
            is Event.LocalCandidate -> {
                secure.send(SealedBody.Candidate(event.candidate, event.mid))
            }

            is Event.Remote -> {
                onRemote(event.body)
            }

            is Event.Path -> {
                path = event.path
                val current = mutableState.value
                if (current is LinkState.Connected) mutableState.value = current.copy(path = event.path)
                applyQuality()
            }

            Event.ControlOpened -> {
                onControlOpened()
            }

            is Event.ControlReceived -> {
                onControl(event.message)
            }

            is Event.LocalQuality -> {
                quality = event.quality
                if (controlOpen) control.send(event.quality)
            }

            Event.QualityRecheck -> {
                checkDisplays()
                applyQuality()
            }

            is Event.LocalSelectDisplay -> {
                if (controlOpen) control.send(ControlMessage.SelectDisplay(event.index))
            }

            is Event.ClipboardBaseline -> {
                clipboardSync?.remember(event.text)
            }

            is Event.LocalClipboard -> {
                if (clipboardSync?.onLocalText(event.text) == true) log.d { "已发送剪贴板文本" }
            }

            is Event.AuxChunk -> {
                aux.accept(event.bytes)?.let(::onAuxObject)
            }

            is Event.CursorFrame -> {
                if (cursorTracker.onFrame(event.frame)) publishCursor()
            }

            Event.CursorTick -> {
                cursorSender?.tick(activeDisplayId)
            }

            Event.ClockPingTick -> {
                if (controlOpen) control.send(ControlMessage.ClockPing(engine.clockMicros()))
            }

            is Event.ClockPong -> {
                clockSync.add(event.pong, event.receivedAt)
            }

            is Event.State -> {
                return onState(event.state)
            }

            Event.SessionEnded -> {
                return false
            }
        }
        return true
    }

    private suspend fun onRemote(body: SealedBody) {
        when (body) {
            is SealedBody.Offer -> {
                if (secure.role != SessionRole.CONTROLLED || remoteSdp != null) {
                    log.w { "忽略多余的 offer" }
                    return
                }
                remoteSdp = body.sdp
                secure.send(SealedBody.Answer(peer.createAnswer(body.sdp)))
            }

            is SealedBody.Answer -> {
                if (secure.role != SessionRole.CONTROLLER || remoteSdp != null) {
                    log.w { "忽略多余的 answer" }
                    return
                }
                remoteSdp = body.sdp
                peer.setRemoteAnswer(body.sdp)
            }

            is SealedBody.Candidate -> {
                // 空候选表示对方收集结束，引擎不需要。
                if (body.candidate.isNotBlank()) peer.addRemoteCandidate(body.candidate, body.mid)
            }

            else -> {
                log.d { "会话中忽略 ${body::class.simpleName}" }
            }
        }
    }

    private suspend fun onState(state: PeerState): Boolean {
        log.i { "对端连接状态 $state" }
        when (state) {
            PeerState.CONNECTED -> {
                if (mutableState.value is LinkState.Connected) return true
                if (!fingerprintMatches()) {
                    log.w { "DTLS 指纹与已认证 SDP 不一致，按安全违规中止" }
                    secure.abort(CloseReason.SECURITY_VIOLATION, "security-violation")
                    return false
                }
                mutableState.value = LinkState.Connected(path)
                // 主控端先只解码，画面组件挂上图层后引擎直接渲染（只更换渲染目标）。
                if (secure.role == SessionRole.CONTROLLER) {
                    val result = withContext(Dispatchers.Default) { peer.startVideoReceiver() }
                    if (result != VideoStartResult.STARTED) log.w { "视频接收未启动：$result" }
                }
            }

            PeerState.FAILED, PeerState.CLOSED -> {
                secure.abort(CloseReason.NETWORK_FAILED, "connection-failed")
                return false
            }

            // 短暂断开可能自行恢复；ICE restart 属于补齐阶段（ADR-023）。
            PeerState.NEW, PeerState.CONNECTING, PeerState.DISCONNECTED -> {}
        }
        return true
    }

    private fun onControlOpened() {
        controlOpen = true
        when (secure.role) {
            // 编码能力列表在接入 H.265 时填写；目前两端都只有 H.264，由 SDP 协商（docs/04 §9）。
            SessionRole.CONTROLLER -> {
                control.send(
                    ControlMessage.Capabilities(local.platform, displayRefreshRate = local.displayRefreshRate, drawsCursor = drawsCursor),
                )
                control.send(ControlMessage.ClockPing(engine.clockMicros()))
                quality?.let(control::send)
            }

            SessionRole.CONTROLLED -> {
                refreshDisplays()
                val list = displayListMessage(displays, activeDisplayId)
                control.send(ControlMessage.Capabilities(local.platform, displays = list.displays))
                control.send(list)
            }
        }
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
        if (secure.role != SessionRole.CONTROLLED || !controlOpen || !refreshDisplays()) return
        if (activeDisplayId != 0L && displays.none { it.id == activeDisplayId }) {
            log.i { "正在看的显示器已断开，改看主显示器" }
            switchDisplay(0L)
        }
        control.send(displayListMessage(displays, activeDisplayId))
    }

    /**
     * 被控端：采集与输入映射一起换到 [displayId]（0 为主显示器）。新显示器的尺寸要等采集线程切换后才体现在推流状态里，
     * 稍后复核一次编码目标。
     */
    private fun switchDisplay(displayId: Long): Boolean {
        if (mutableCapture.value == CaptureStatus.STREAMING && !peer.selectVideoSenderDisplay(displayId)) return false
        activeDisplayId = displayId
        if (receiver != null) inputInjector?.setDisplay(displayId)
        scope.launch {
            delay(DISPLAY_SWITCH_RECHECK_MILLIS)
            events.send(Event.QualityRecheck)
        }
        return true
    }

    private fun onControl(message: ControlMessage) {
        when {
            secure.role == SessionRole.CONTROLLED && message is ControlMessage.Capabilities -> {
                viewerRefreshRate = message.displayRefreshRate
                applyQuality()
                if (message.drawsCursor) startCursor()
            }

            secure.role == SessionRole.CONTROLLED && message is ControlMessage.SetQuality -> {
                quality = message
                applyQuality()
            }

            secure.role == SessionRole.CONTROLLED && message is ControlMessage.SelectDisplay -> {
                // 选看哪块显示器只影响“看”，仅查看的会话也可以切换（docs/03 §9.2）。
                val display = displays.getOrNull(message.index)
                if (display == null) {
                    log.d { "忽略不存在的显示器序号 ${message.index}" }
                } else if (switchDisplay(display.id)) {
                    log.i { "改看第 ${message.index + 1} 块显示器（${display.width}×${display.height}）" }
                    control.send(displayListMessage(displays, activeDisplayId))
                }
            }

            secure.role == SessionRole.CONTROLLER && message is ControlMessage.VideoState -> {
                mutableRemoteVideo.value = message
            }

            secure.role == SessionRole.CONTROLLER && message is ControlMessage.DisplayList -> {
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
        if (cursorSender != null) return
        val reader = cursorReader ?: return
        cursorSender = CursorSender(peer, reader, aux)
        if (mutableCapture.value == CaptureStatus.STREAMING) peer.showVideoSenderCursor(false)
        cursorWanted.value = true
        log.i { "主控端本地绘制光标，开始发送光标位置" }
    }

    /** 收到的 gorc-aux 对象按类型分发：光标形状只有主控端处理；剪贴板只在授予时处理（没有 [clipboardSync] 就丢弃）。 */
    private fun onAuxObject(obj: AuxObject) {
        when (obj.kind) {
            AuxKind.CURSOR_SHAPE.code -> {
                if (secure.role == SessionRole.CONTROLLER && cursorTracker.onShape(obj.transferId, obj.data)) publishCursor()
            }

            AuxKind.CLIPBOARD_TEXT.code -> {
                clipboardSync?.let {
                    it.onRemoteText(obj.data)
                    log.d { "已写入对方的剪贴板文本" }
                }
            }

            // 剪贴板图片在 V1.x 支持；未知类型忽略（docs/03 §2 只追加）。
            else -> {}
        }
    }

    private fun publishCursor() {
        val displays = mutableRemoteDisplays.value
        val scale =
            displays
                ?.displays
                ?.getOrNull(displays.active)
                ?.scale
                ?.takeIf { it > 0f } ?: 1f
        mutableRemoteCursor.value = cursorTracker.current(scale)
    }

    /**
     * 被控端：按档位、链路与推流状态算编码目标，变化时下发引擎并告诉主控端（docs/04 §3）。
     * 需要三者齐备：主控端的画质偏好、链路类型（建链时即报告）、正在推流。用户切换档位时立即按新档位计算。
     */
    private fun applyQuality() {
        if (secure.role != SessionRole.CONTROLLED || mutableCapture.value != CaptureStatus.STREAMING) return
        val preference = quality ?: return
        val currentPath = path ?: return
        val state = peer.videoSenderState() ?: return
        val target = videoTarget(preference, state, viewerRefreshRate, currentPath) ?: return
        if (target == appliedTarget) return
        if (!peer.setVideoSenderTarget(maxOf(target.width, target.height), target.fps, target.bitrateKbps)) return
        appliedTarget = target
        log.i { "画质 ${preference.mode}（$currentPath）：${target.width}×${target.height}，${target.fps} fps，${target.bitrateKbps} kbps" }
        control.send(ControlMessage.VideoState(VideoCodec.H264, target.width, target.height, target.fps, target.bitrateKbps))
    }

    /**
     * 轮询本机剪贴板（桌面系统没有跨平台的变化通知）：读到与上次不同的文本就交给事件循环，由 [ClipboardSync] 判断是否发送。
     * 开始时的内容只记下不发送。读剪贴板可能被别的程序短暂占用而阻塞，放在后台线程。
     */
    private suspend fun pollClipboard(access: ClipboardAccess) {
        var lastRead = withContext(Dispatchers.Default) { access.readText() }
        events.send(Event.ClipboardBaseline(lastRead))
        while (true) {
            delay(CLIPBOARD_POLL_MILLIS)
            val text = withContext(Dispatchers.Default) { access.readText() } ?: continue
            if (text == lastRead) continue
            lastRead = text
            events.send(Event.LocalClipboard(text))
        }
    }

    /** docs/03 §6.6 第 3 条：实际出示的证书指纹必须与已认证 SDP 中声明的一致。 */
    private fun fingerprintMatches(): Boolean {
        val expected = remoteSdp?.let(::sdpFingerprints).orEmpty()
        val actual = peer.remoteFingerprint()?.let(::normalizeFingerprint) ?: return false
        // SDP 可以在会话级与媒体级都写指纹，但必须是同一个；出现多个不同值也按不一致处理。
        return expected.size == 1 && expected.single() == actual
    }

    /** 被控端：开始采集推流。没有权限时弹出系统授权，会话继续（对方先看到黑屏），提示条提示授权后重启。 */
    private suspend fun startCapture() {
        val result = withContext(Dispatchers.Default) { peer.startVideoSender(VideoSenderConfig(source = videoSource)) }
        mutableCapture.value =
            when (result) {
                VideoStartResult.STARTED -> {
                    CaptureStatus.STREAMING
                }

                VideoStartResult.PERMISSION_DENIED -> {
                    withContext(Dispatchers.Default) { engine.screenCapturePermission(request = true) }
                    CaptureStatus.PERMISSION_REQUIRED
                }

                VideoStartResult.NOT_SUPPORTED -> {
                    CaptureStatus.UNSUPPORTED
                }

                VideoStartResult.FAILED -> {
                    CaptureStatus.FAILED
                }
            }
        log.i { "屏幕采集：${mutableCapture.value}" }
    }

    /**
     * 被控端：会话授予 control 权限时开始接收输入。没有“辅助功能”权限时弹出系统授权并继续接收
     * （未授权期间系统丢弃注入的事件），之后定时复查，授权后无须重启即生效。
     */
    private fun CoroutineScope.startInput() {
        if (!controlGranted) return
        val injector = inputInjector
        if (injector == null) {
            mutableInput.value = InputStatus.UNSUPPORTED
            log.i { "本平台还不能被控制，只共享画面" }
            return
        }
        receiver = InputReceiver(injector, peer).also { it.attach() }
        // 输入映射是引擎里的全局状态：每次会话从主显示器开始，与采集一致。
        injector.setDisplay(0L)
        if (injector.hasPermission(request = false)) {
            mutableInput.value = InputStatus.READY
        } else {
            injector.hasPermission(request = true)
            mutableInput.value = InputStatus.PERMISSION_REQUIRED
            launch {
                while (!injector.hasPermission(request = false)) delay(PERMISSION_POLL_MILLIS)
                mutableInput.value = InputStatus.READY
                log.i { "输入注入权限已授予" }
            }
        }
        log.i { "输入注入：${mutableInput.value}" }
    }

    private sealed interface Event {
        class LocalCandidate(
            val candidate: String,
            val mid: String,
        ) : Event

        class Remote(
            val body: SealedBody,
        ) : Event

        class State(
            val state: PeerState,
        ) : Event

        class Path(
            val path: ConnectionPath,
        ) : Event

        data object ControlOpened : Event

        class ControlReceived(
            val message: ControlMessage,
        ) : Event

        class LocalSelectDisplay(
            val index: Int,
        ) : Event

        class LocalQuality(
            val quality: ControlMessage.SetQuality,
        ) : Event

        data object QualityRecheck : Event

        class ClipboardBaseline(
            val text: String?,
        ) : Event

        class LocalClipboard(
            val text: String,
        ) : Event

        class AuxChunk(
            val bytes: ByteArray,
        ) : Event

        class CursorFrame(
            val frame: RealtimeFrame,
        ) : Event

        data object CursorTick : Event

        data object ClockPingTick : Event

        class ClockPong(
            val pong: ControlMessage.ClockPong,
            val receivedAt: Long,
        ) : Event

        data object SessionEnded : Event
    }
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

/** 换显示器后多久复核一次编码目标：等采集线程切换完、推流状态更新为新显示器的尺寸。 */
private const val DISPLAY_SWITCH_RECHECK_MILLIS = 500L

/** 主控端最多显示的显示器数量。 */
private const val MAX_REMOTE_DISPLAYS = 16

/** 被控端复核编码目标的间隔；目标没变时不做任何事。 */
private const val QUALITY_RECHECK_MILLIS = 2_000L

/** 时钟对齐的间隔（docs/03 §9.2）。 */
private const val CLOCK_PING_INTERVAL_MILLIS = 2_000L

/** 光标形状对象的上限（docs/03 §9.4）：8 字节头 + 256 × 256 × 4。 */
private const val CURSOR_SHAPE_MAX_BYTES = 8 + CursorShape.MAX_SIDE * CursorShape.MAX_SIDE * 4

/** 剪贴板轮询间隔：复制后半秒内到达对方，读一次剪贴板的开销可以忽略。 */
private const val CLIPBOARD_POLL_MILLIS = 500L
