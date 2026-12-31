package com.go.rc.core.rtc

import com.go.rc.core.engine.CODEC_HARDWARE
import com.go.rc.core.engine.CODEC_SOFTWARE
import com.go.rc.core.engine.EngineChannelSpec
import com.go.rc.core.engine.EngineCursor
import com.go.rc.core.engine.EngineException
import com.go.rc.core.engine.EngineIceServer
import com.go.rc.core.engine.EngineInput
import com.go.rc.core.engine.EnginePeer
import com.go.rc.core.engine.EnginePeerCallbacks
import com.go.rc.core.engine.EnginePeerConfig
import com.go.rc.core.engine.EnginePrivacyCover
import com.go.rc.core.engine.EnginePrivacyScreen
import com.go.rc.core.engine.EngineRtc
import com.go.rc.core.engine.EngineSessionUnlock
import com.go.rc.core.engine.EngineVideoSenderConfig
import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.GORC_ERR_NOT_SUPPORTED
import com.go.rc.core.engine.GORC_ERR_PERMISSION_DENIED
import com.go.rc.core.engine.ICE_POLICY_ALL
import com.go.rc.core.engine.ICE_POLICY_RELAY
import com.go.rc.core.engine.INPUT_OBSTACLE_ELEVATED_WINDOW
import com.go.rc.core.engine.INPUT_OBSTACLE_SECURE_DESKTOP
import com.go.rc.core.engine.INPUT_OBSTACLE_UNRESPONSIVE
import com.go.rc.core.engine.PATH_LAN_DIRECT
import com.go.rc.core.engine.PATH_P2P
import com.go.rc.core.engine.PATH_RELAY
import com.go.rc.core.engine.PEER_ROLE_CONTROLLED
import com.go.rc.core.engine.PEER_ROLE_CONTROLLER
import com.go.rc.core.engine.VIDEO_SOURCE_SCREEN
import com.go.rc.core.engine.VIDEO_SOURCE_TEST_PATTERN
import com.go.rc.core.engine.loadRtc
import com.go.rc.core.log.Logger
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.ChannelFormat
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.InputObstacle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

actual fun platformRtcEngine(): RtcEngine? = Engines.loadRtc()?.let(::NativeRtcEngine)

private val log = Logger("rtc")

/** 原生引擎（libdatachannel）上的 [RtcEngine]：Android、iOS、鸿蒙、Windows、macOS 共用。 */
internal class NativeRtcEngine(
    private val engine: EngineRtc,
) : RtcEngine {
    override fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer {
        require(config.certificate == null) { "原生引擎只使用每次会话生成的一次性证书（docs/03 §6.6）" }
        return NativeRtcPeer(engine, config, listener)
    }

    override fun screenCapturePermission(request: Boolean): Boolean? = engine.screenCapturePermission(request)

    override fun stopScreenCapture() = engine.stopScreenCapture()

    override val inputInjector: InputInjector? by lazy { engine.input?.let(::NativeInputInjector) }

    override val cursorReader: CursorReader? by lazy { engine.cursor?.let(::NativeCursorReader) }

    override fun clockMicros(): Long = engine.clockMicros()

    override val privacyScreen: PrivacyScreen? by lazy { engine.privacyScreen?.let(::NativePrivacyScreen) }

    override val sessionLock: SessionLock? by lazy {
        engine.sessionLock?.let { lock ->
            SessionLock {
                try {
                    lock.lock()
                    true
                } catch (error: EngineException) {
                    log.w(error) { "锁定会话失败" }
                    false
                }
            }
        }
    }

    override val sessionUnlock: SessionUnlock? by lazy { engine.sessionUnlock?.let(::NativeSessionUnlock) }

    override val capturesAudio: Boolean get() = engine.audioCaptureSupported()

    override fun displays(): List<DisplayDescriptor> =
        try {
            engine.displays().orEmpty().map {
                DisplayDescriptor(it.id, it.x, it.y, it.width, it.height, it.refreshRate, it.scalePercent, it.primary, it.name)
            }
        } catch (error: EngineException) {
            log.w(error) { "枚举显示器失败" }
            emptyList()
        }
}

private class NativeSessionUnlock(
    private val session: EngineSessionUnlock,
) : SessionUnlock {
    override fun isLocked(): Boolean = attempt("查询锁屏") { session.isLocked() } ?: false

    override fun wake(): Boolean = attempt("点亮屏幕") { session.wake() } != null

    override fun checkPassword(password: ByteArray): Boolean? = attempt("验证登录密码") { session.checkPassword(password) }

    override fun unlock(password: ByteArray): UnlockResult =
        when (attempt("自动解锁") { session.unlock(password) }) {
            true -> UnlockResult.UNLOCKED
            false -> UnlockResult.WRONG_PASSWORD
            null -> UnlockResult.FAILED
        }

    private inline fun <T : Any> attempt(
        what: String,
        block: () -> T,
    ): T? =
        try {
            block()
        } catch (error: EngineException) {
            log.w(error) { "${what}失败" }
            null
        }
}

private class NativePrivacyScreen(
    private val screen: EnginePrivacyScreen,
) : PrivacyScreen {
    override fun show(covers: List<PrivacyCover>): Boolean =
        attempt("显示隐私屏") { screen.show(covers.map { EnginePrivacyCover(it.displayId, it.width, it.height, it.bgra) }) }

    override fun hide(): Boolean = attempt("撤掉隐私屏") { screen.hide() }

    private inline fun attempt(
        what: String,
        block: () -> Unit,
    ): Boolean =
        try {
            block()
            true
        } catch (error: EngineException) {
            log.w(error) { "${what}失败" }
            false
        }
}

/** 以显示器刷新率调用：失败不逐次记日志，只返回 null。 */
private class NativeCursorReader(
    private val cursor: EngineCursor,
) : CursorReader {
    override fun state(displayId: Long): CursorSample? =
        try {
            cursor.state(displayId)?.let { CursorSample(it.visible, it.x, it.y, it.shapeId) }
        } catch (_: EngineException) {
            null
        }

    override fun shape(shapeId: Long): ByteArray? =
        try {
            cursor.shape(shapeId)
        } catch (error: EngineException) {
            log.w(error) { "取光标形状失败" }
            null
        }
}

/** 引擎结果码 0 为成功；失败不逐个记日志（每秒可能上百个事件），由会话层按需统计。 */
private class NativeInputInjector(
    private val input: EngineInput,
) : InputInjector {
    override fun hasPermission(request: Boolean): Boolean = input.permission(request)

    override fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Boolean = input.pointer(x, y, buttons) == 0

    override fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Boolean = input.wheel(deltaX, deltaY) == 0

    override fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Boolean = input.key(usage, pressed, modifiers) == 0

    override fun text(text: String): Boolean = input.text(text) == 0

    override fun releaseAll() {
        input.reset()
    }

    override fun setDisplay(displayId: Long): Boolean = input.setDisplay(displayId) == 0

    override fun obstacle(): InputObstacle =
        when (input.obstacle()) {
            INPUT_OBSTACLE_ELEVATED_WINDOW -> InputObstacle.ELEVATED_WINDOW
            INPUT_OBSTACLE_SECURE_DESKTOP -> InputObstacle.SECURE_DESKTOP
            INPUT_OBSTACLE_UNRESPONSIVE -> InputObstacle.UNRESPONSIVE
            else -> InputObstacle.NONE
        }
}

@OptIn(ExperimentalAtomicApi::class)
private class NativeRtcPeer(
    engine: EngineRtc,
    config: PeerConfig,
    private val listener: PeerListener,
) : RtcPeer {
    private val channels: Map<Int, NativeDataChannel> = DataChannelSpec.entries.associate { it.streamId to NativeDataChannel(it, this) }
    private val closed = AtomicBoolean(false)

    // 画面组件最后设置的渲染目标（0 为没有）。会话层“开始解码”时沿用它，不会把画面组件刚挂上的窗口摘掉。
    private val renderTarget = AtomicLong(0L)

    // 全部 5 条通道在创建时就交给引擎：预协商通道两端各自建好，SDP 里只需一条 application 媒体行（docs/03 §9.1）。
    private val peer: EnginePeer =
        rtcCall("创建对端连接") {
            engine.createPeer(
                EnginePeerConfig(
                    role = if (config.role == PeerRole.CONTROLLER) PEER_ROLE_CONTROLLER else PEER_ROLE_CONTROLLED,
                    iceServers =
                        config.iceServers.flatMap { server ->
                            server.urls.map { EngineIceServer(it, server.username, server.credential) }
                        },
                    icePolicy = if (config.iceTransportPolicy == IceTransportPolicy.RELAY_ONLY) ICE_POLICY_RELAY else ICE_POLICY_ALL,
                    channels =
                        DataChannelSpec.entries.map {
                            EngineChannelSpec(id = it.streamId, label = it.label, ordered = it.ordered, maxRetransmits = it.maxRetransmits)
                        },
                    bindAddress = config.bindAddress,
                ),
                Callbacks(),
            )
        }

    init {
        if (config.audio) rtcCall("启用声音") { peer.enableAudio() }
    }

    override suspend fun createOffer(): String = withContext(Dispatchers.Default) { rtcCall("生成 offer") { peer.createOffer() } }

    override suspend fun createAnswer(remoteOffer: String): String =
        withContext(Dispatchers.Default) { rtcCall("生成 answer") { peer.createAnswer(remoteOffer) } }

    override suspend fun setRemoteAnswer(answer: String) {
        withContext(Dispatchers.Default) { rtcCall("设置 answer") { peer.setRemoteAnswer(answer) } }
    }

    override fun addRemoteCandidate(
        candidate: String,
        mid: String,
    ) {
        rtcCall("添加对端候选") { peer.addRemoteCandidate(candidate, mid) }
    }

    override fun openChannel(spec: DataChannelSpec): RtcDataChannel = checkNotNull(channels[spec.streamId]) { "未知通道 ${spec.label}" }

    override fun remoteFingerprint(): String? = rtcCall("读取对端指纹") { peer.remoteFingerprint() }

    override fun startVideoSender(config: VideoSenderConfig): VideoStartResult =
        videoStart("开始视频发送") {
            peer.startVideoSender(
                EngineVideoSenderConfig(
                    source = if (config.source == VideoSource.TEST_PATTERN) VIDEO_SOURCE_TEST_PATTERN else VIDEO_SOURCE_SCREEN,
                    maxLongSide = config.maxLongSide,
                    fps = config.fps,
                    bitrateKbps = config.bitrateKbps,
                    showCursor = config.showCursor,
                ),
            )
        }

    override fun stopVideoSender() = ignoreWhenClosed { peer.stopVideoSender() }

    override fun requestKeyframe() = ignoreWhenClosed { peer.requestKeyframe() }

    override fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ): Boolean {
        if (closed.load()) return false
        return try {
            peer.setVideoSenderTarget(maxLongSide, fps, bitrateKbps)
            true
        } catch (_: IllegalStateException) {
            false // 与 close 并发
        } catch (error: EngineException) {
            log.w(error) { "调整视频发送失败" }
            false
        }
    }

    override fun selectVideoSenderDisplay(displayId: Long): Boolean {
        if (closed.load()) return false
        return try {
            peer.selectVideoSenderDisplay(displayId)
            true
        } catch (_: IllegalStateException) {
            false // 与 close 并发
        } catch (error: EngineException) {
            log.w(error) { "切换采集的显示器失败" }
            false
        }
    }

    override fun showVideoSenderCursor(show: Boolean): Boolean {
        if (closed.load()) return false
        return try {
            peer.showVideoSenderCursor(show)
            true
        } catch (_: IllegalStateException) {
            false // 与 close 并发
        } catch (error: EngineException) {
            log.w(error) { "切换画面里的光标失败" }
            false
        }
    }

    override fun videoSenderState(): VideoSenderState? {
        if (closed.load()) return null
        val state =
            try {
                peer.videoSenderState()
            } catch (_: IllegalStateException) {
                null
            } catch (error: EngineException) {
                log.w(error) { "读取视频发送状态失败" }
                null
            } ?: return null
        return VideoSenderState(
            sourceWidth = state.sourceWidth,
            sourceHeight = state.sourceHeight,
            refreshRate = state.refreshRate,
            width = state.width,
            height = state.height,
            fps = state.fps,
            bitrateKbps = state.bitrateKbps,
        )
    }

    override fun startVideoReceiver(): VideoStartResult = applyRenderTarget(renderTarget.load())

    override fun setVideoRenderTarget(renderTarget: Long): VideoStartResult {
        this.renderTarget.store(renderTarget)
        return applyRenderTarget(renderTarget)
    }

    /**
     * 读出目标与调用引擎之间可能被另一方改掉目标：调用后复核，不一致就用最新目标再调一次。
     * 最后一次调用引擎的一方复核时一定读到最新目标，所以引擎里最终是最新目标；引擎对同一目标的重复设置不做事。
     */
    private fun applyRenderTarget(first: Long): VideoStartResult {
        var target = first
        while (true) {
            val result = videoStart("开始视频接收") { peer.startVideoReceiver(target) }
            val latest = renderTarget.load()
            if (result != VideoStartResult.STARTED || latest == target) return result
            target = latest
        }
    }

    override fun stopVideoReceiver() = ignoreWhenClosed { peer.stopVideoReceiver() }

    override fun startAudioSender(source: AudioSourceKind): AudioStartResult =
        audioStart("开始发送声音") { peer.startAudioSender(tone = source == AudioSourceKind.TONE) }

    override fun stopAudioSender() = ignoreWhenClosed { peer.stopAudioSender() }

    override fun startAudioReceiver(output: AudioOutput): AudioStartResult =
        audioStart("开始播放声音") { peer.startAudioReceiver(discard = output == AudioOutput.DISCARD) }

    override fun stopAudioReceiver() = ignoreWhenClosed { peer.stopAudioReceiver() }

    override fun audioStats(): AudioStats {
        if (closed.load()) return AudioStats()
        return try {
            peer.audioStats().let {
                AudioStats(
                    it.packetsSent,
                    it.packetsReceived,
                    it.packetsLost,
                    it.framesConcealed,
                    it.bufferMillis,
                    it.peakPermille / 1000.0,
                )
            }
        } catch (_: IllegalStateException) {
            AudioStats()
        }
    }

    private fun audioStart(
        operation: String,
        block: () -> Unit,
    ): AudioStartResult =
        when (videoStart(operation, block)) {
            VideoStartResult.STARTED -> AudioStartResult.STARTED
            VideoStartResult.PERMISSION_DENIED -> AudioStartResult.PERMISSION_DENIED
            VideoStartResult.NOT_SUPPORTED -> AudioStartResult.NOT_SUPPORTED
            VideoStartResult.FAILED -> AudioStartResult.FAILED
        }

    override fun videoStats(): VideoStats {
        if (closed.load()) return VideoStats()
        val stats =
            try {
                peer.videoStats()
            } catch (_: IllegalStateException) {
                return VideoStats()
            }
        return VideoStats(
            framesSent = stats.framesSent,
            keyframesSent = stats.keyframesSent,
            framesReceived = stats.framesReceived,
            framesDecoded = stats.framesDecoded,
            framesDropped = stats.framesDropped,
            width = stats.width,
            height = stats.height,
        )
    }

    override fun videoDetails(): VideoDetails {
        if (closed.load()) return VideoDetails()
        val details =
            try {
                peer.videoDetails()
            } catch (_: IllegalStateException) {
                return VideoDetails()
            } catch (error: EngineException) {
                log.w(error) { "读取编解码细节失败" }
                return VideoDetails()
            }
        return VideoDetails(
            encoder = codecDetails(details.encoderKind, details.encoderName),
            encodeMicros = details.encoderMicros.takeIf { it > 0 },
            decoder = codecDetails(details.decoderKind, details.decoderName),
            bytesReceived = details.bytesReceived,
        )
    }

    private fun codecDetails(
        kind: Int,
        name: String,
    ): CodecDetails? =
        when (kind) {
            CODEC_HARDWARE -> CodecDetails(hardware = true, name)
            CODEC_SOFTWARE -> CodecDetails(hardware = false, name)
            else -> if (name.isEmpty()) null else CodecDetails(hardware = null, name)
        }

    override fun videoLatency(): VideoLatency? {
        if (closed.load()) return null
        val latency =
            try {
                peer.videoLatency()
            } catch (_: IllegalStateException) {
                return null
            } catch (error: EngineException) {
                log.w(error) { "读取延迟统计失败" }
                return null
            }
        if (latency.samples <= 0) return null
        return VideoLatency(latency.samples, latency.p50Micros, latency.p95Micros)
    }

    override fun networkState(): NetworkState? {
        if (closed.load()) return null
        return try {
            peer.networkState()?.let { NetworkState(it.availableKbps, it.rttMs, it.lossPermille / 1000.0) }
        } catch (_: IllegalStateException) {
            null
        } catch (error: EngineException) {
            log.w(error) { "读取网络状况失败" }
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        peer.destroy()
        log.i { "对端连接已关闭" }
    }

    fun send(
        spec: DataChannelSpec,
        bytes: ByteArray,
        binary: Boolean,
    ): Boolean {
        if (closed.load()) return false
        return try {
            peer.send(spec.streamId, bytes, binary)
        } catch (_: IllegalStateException) {
            false // 与 close 并发：连接已关闭
        } catch (error: EngineException) {
            log.w(error) { "通道 ${spec.label} 发送失败" }
            false
        }
    }

    fun bufferedAmount(spec: DataChannelSpec): Long =
        try {
            if (closed.load()) 0 else peer.bufferedAmount(spec.streamId)
        } catch (_: IllegalStateException) {
            0
        }

    private fun videoStart(
        operation: String,
        block: () -> Unit,
    ): VideoStartResult {
        if (closed.load()) return VideoStartResult.FAILED
        return try {
            block()
            VideoStartResult.STARTED
        } catch (error: EngineException) {
            when (error.code) {
                GORC_ERR_PERMISSION_DENIED -> {
                    VideoStartResult.PERMISSION_DENIED
                }

                GORC_ERR_NOT_SUPPORTED -> {
                    VideoStartResult.NOT_SUPPORTED
                }

                else -> {
                    log.w(error) { "$operation 失败" }
                    VideoStartResult.FAILED
                }
            }
        } catch (_: IllegalStateException) {
            VideoStartResult.FAILED
        }
    }

    private inline fun ignoreWhenClosed(block: () -> Unit) {
        if (closed.load()) return
        try {
            block()
        } catch (_: IllegalStateException) {
            // 与 close 并发
        } catch (error: EngineException) {
            log.w(error) { "视频控制失败" }
        }
    }

    /** 引擎回调：只做类型转换与转发（docs/05 §3：引擎回调线程上不做耗时工作）。 */
    private inner class Callbacks : EnginePeerCallbacks {
        override fun onLocalCandidate(
            candidate: String,
            mid: String,
        ) = listener.onLocalCandidate(candidate, mid)

        override fun onStateChanged(state: Int) {
            val mapped = PeerState.entries.getOrNull(state) ?: PeerState.FAILED
            log.i { "连接状态：$mapped" }
            listener.onStateChanged(mapped)
        }

        override fun onPathChanged(path: Int) {
            val mapped =
                when (path) {
                    PATH_LAN_DIRECT -> ConnectionPath.LAN_DIRECT
                    PATH_P2P -> ConnectionPath.P2P
                    PATH_RELAY -> ConnectionPath.RELAY
                    else -> return
                }
            log.i { "链路：$mapped" }
            listener.onPathChanged(mapped)
        }

        override fun onChannelOpen(channelId: Int) {
            channels[channelId]?.onOpen()
        }

        override fun onChannelClosed(channelId: Int) {
            channels[channelId]?.onClosed()
        }

        override fun onChannelMessage(
            channelId: Int,
            data: ByteArray,
            binary: Boolean,
        ) {
            channels[channelId]?.onMessage(data, binary)
        }
    }
}

/** 引擎错误转成 [RtcException]，调用方不必依赖 core:engine 的类型。 */
private inline fun <T> rtcCall(
    operation: String,
    block: () -> T,
): T =
    try {
        block()
    } catch (error: EngineException) {
        throw RtcException("$operation 失败（${error.code}）", error)
    }

@OptIn(ExperimentalAtomicApi::class)
private class NativeDataChannel(
    override val spec: DataChannelSpec,
    private val peer: NativeRtcPeer,
) : RtcDataChannel {
    /** 每个监听器只收到一次 onOpen：通道打开与设置监听器可能在两个线程上同时发生。 */
    private class Subscription(
        val listener: DataChannelListener,
    ) {
        val openDelivered = AtomicBoolean(false)
    }

    private val subscription = AtomicReference<Subscription?>(null)
    private val open = AtomicBoolean(false)

    override val bufferedAmount: Long get() = peer.bufferedAmount(spec)

    override fun send(bytes: ByteArray): Boolean = peer.send(spec, bytes, binary = true)

    override fun send(text: String): Boolean = peer.send(spec, text.encodeToByteArray(), binary = false)

    override fun setListener(listener: DataChannelListener?) {
        val next = listener?.let(::Subscription)
        subscription.store(next)
        if (next != null && open.load()) deliverOpen(next)
    }

    override fun close() {
        subscription.store(null)
    }

    fun onOpen() {
        open.store(true)
        subscription.load()?.let(::deliverOpen)
    }

    fun onClosed() {
        open.store(false)
        subscription.load()?.listener?.onClosed()
    }

    fun onMessage(
        data: ByteArray,
        binary: Boolean,
    ) {
        val listener = subscription.load()?.listener ?: return
        // JSON 通道按文本收发；对端用错类型时仍按通道格式解释，由上层的解析做校验。
        if (!binary || spec.format == ChannelFormat.JSON) {
            listener.onText(data.decodeToString())
        } else {
            listener.onBinary(data)
        }
    }

    private fun deliverOpen(subscription: Subscription) {
        if (subscription.openDelivered.compareAndSet(false, true)) subscription.listener.onOpen()
    }
}
