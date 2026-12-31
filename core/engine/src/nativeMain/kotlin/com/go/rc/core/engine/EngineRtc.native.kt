package com.go.rc.core.engine

import cnames.structs.gorc_peer
import com.go.rc.core.engine.cinterop.GORC_AUDIO_OUTPUT_DEVICE
import com.go.rc.core.engine.cinterop.GORC_AUDIO_OUTPUT_DISCARD
import com.go.rc.core.engine.cinterop.GORC_AUDIO_SOURCE_SYSTEM
import com.go.rc.core.engine.cinterop.GORC_AUDIO_SOURCE_TONE
import com.go.rc.core.engine.cinterop.gorc_audio_capture_supported
import com.go.rc.core.engine.cinterop.gorc_audio_enable
import com.go.rc.core.engine.cinterop.gorc_audio_get_stats
import com.go.rc.core.engine.cinterop.gorc_audio_receiver_start
import com.go.rc.core.engine.cinterop.gorc_audio_receiver_stop
import com.go.rc.core.engine.cinterop.gorc_audio_sender_start
import com.go.rc.core.engine.cinterop.gorc_audio_sender_stop
import com.go.rc.core.engine.cinterop.gorc_audio_stats
import com.go.rc.core.engine.cinterop.gorc_channel_buffered_amount
import com.go.rc.core.engine.cinterop.gorc_channel_send
import com.go.rc.core.engine.cinterop.gorc_channel_spec
import com.go.rc.core.engine.cinterop.gorc_clock_now_us
import com.go.rc.core.engine.cinterop.gorc_cursor_copy_shape
import com.go.rc.core.engine.cinterop.gorc_cursor_get_state
import com.go.rc.core.engine.cinterop.gorc_cursor_state
import com.go.rc.core.engine.cinterop.gorc_display_info
import com.go.rc.core.engine.cinterop.gorc_display_list
import com.go.rc.core.engine.cinterop.gorc_free
import com.go.rc.core.engine.cinterop.gorc_ice_server
import com.go.rc.core.engine.cinterop.gorc_input_key
import com.go.rc.core.engine.cinterop.gorc_input_obstacle
import com.go.rc.core.engine.cinterop.gorc_input_permission
import com.go.rc.core.engine.cinterop.gorc_input_pointer
import com.go.rc.core.engine.cinterop.gorc_input_reset
import com.go.rc.core.engine.cinterop.gorc_input_set_display
import com.go.rc.core.engine.cinterop.gorc_input_text
import com.go.rc.core.engine.cinterop.gorc_input_wheel
import com.go.rc.core.engine.cinterop.gorc_network_state
import com.go.rc.core.engine.cinterop.gorc_peer_add_remote_candidate
import com.go.rc.core.engine.cinterop.gorc_peer_callbacks
import com.go.rc.core.engine.cinterop.gorc_peer_config
import com.go.rc.core.engine.cinterop.gorc_peer_create
import com.go.rc.core.engine.cinterop.gorc_peer_create_answer
import com.go.rc.core.engine.cinterop.gorc_peer_create_offer
import com.go.rc.core.engine.cinterop.gorc_peer_destroy
import com.go.rc.core.engine.cinterop.gorc_peer_get_network
import com.go.rc.core.engine.cinterop.gorc_peer_remote_fingerprint
import com.go.rc.core.engine.cinterop.gorc_peer_set_remote_answer
import com.go.rc.core.engine.cinterop.gorc_screen_capture_permission
import com.go.rc.core.engine.cinterop.gorc_screen_capture_stop
import com.go.rc.core.engine.cinterop.gorc_video_details
import com.go.rc.core.engine.cinterop.gorc_video_get_details
import com.go.rc.core.engine.cinterop.gorc_video_get_latency
import com.go.rc.core.engine.cinterop.gorc_video_get_stats
import com.go.rc.core.engine.cinterop.gorc_video_latency
import com.go.rc.core.engine.cinterop.gorc_video_receiver_start
import com.go.rc.core.engine.cinterop.gorc_video_receiver_stop
import com.go.rc.core.engine.cinterop.gorc_video_sender_config
import com.go.rc.core.engine.cinterop.gorc_video_sender_get_state
import com.go.rc.core.engine.cinterop.gorc_video_sender_request_keyframe
import com.go.rc.core.engine.cinterop.gorc_video_sender_select_display
import com.go.rc.core.engine.cinterop.gorc_video_sender_set_target
import com.go.rc.core.engine.cinterop.gorc_video_sender_show_cursor
import com.go.rc.core.engine.cinterop.gorc_video_sender_start
import com.go.rc.core.engine.cinterop.gorc_video_sender_state
import com.go.rc.core.engine.cinterop.gorc_video_sender_stop
import com.go.rc.core.engine.cinterop.gorc_video_stats
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.memcpy
import platform.posix.size_t
import platform.posix.size_tVar

// iOS 与鸿蒙经 cinterop 直接调用 engine.h 的对端连接 API。回调的 user 指针是 Kotlin 回调对象的 StableRef，
// gorc_peer_destroy 返回后（不再有回调）才释放。
@OptIn(ExperimentalForeignApi::class)
private object CinteropEngineRtc : EngineRtc {
    override fun createPeer(
        config: EnginePeerConfig,
        callbacks: EnginePeerCallbacks,
    ): EnginePeer =
        memScoped {
            val servers = if (config.iceServers.isEmpty()) null else allocArray<gorc_ice_server>(config.iceServers.size)
            config.iceServers.forEachIndexed { index, server ->
                servers!![index].url = server.url.cstr.ptr
                servers[index].username = server.username?.cstr?.ptr
                servers[index].credential = server.credential?.cstr?.ptr
            }
            val channels = if (config.channels.isEmpty()) null else allocArray<gorc_channel_spec>(config.channels.size)
            config.channels.forEachIndexed { index, spec ->
                channels!![index].id = spec.id
                channels[index].label = spec.label.cstr.ptr
                channels[index].ordered = if (spec.ordered) 1 else 0
                channels[index].max_retransmits = spec.maxRetransmits ?: -1
            }
            val nativeConfig = alloc<gorc_peer_config>()
            nativeConfig.role = config.role
            nativeConfig.ice_servers = servers
            nativeConfig.ice_server_count = config.iceServers.size.convert()
            nativeConfig.ice_transport_policy = config.icePolicy
            nativeConfig.channels = channels
            nativeConfig.channel_count = config.channels.size.convert()
            nativeConfig.bind_address = config.bindAddress?.cstr?.ptr
            val nativeCallbacks = callbackTable()
            val out = alloc<CPointerVar<gorc_peer>>()
            val ref = StableRef.create(callbacks)
            val result = gorc_peer_create(nativeConfig.ptr, nativeCallbacks.ptr, ref.asCPointer(), out.ptr)
            val peer = out.value
            if (result != 0 || peer == null) {
                ref.dispose()
                checkRtcResult(if (result != 0) result else -3, "创建对端连接")
            }
            CinteropEnginePeer(checkNotNull(peer), ref)
        }

    override fun screenCapturePermission(request: Boolean): Boolean? {
        val result = gorc_screen_capture_permission(if (request) 1 else 0)
        if (result == GORC_ERR_NOT_SUPPORTED) return null
        return checkRtcResult(result, "查询屏幕采集权限") == 1
    }

    override fun stopScreenCapture() {
        gorc_screen_capture_stop()
    }

    override val input: EngineInput? by lazy {
        if (gorc_input_permission(0) == GORC_ERR_NOT_SUPPORTED) null else CinteropEngineInput
    }

    override fun clockMicros(): Long = gorc_clock_now_us()

    override fun audioCaptureSupported(): Boolean = gorc_audio_capture_supported() == 1

    override val cursor: EngineCursor? by lazy {
        val supported =
            memScoped {
                val state = alloc<gorc_cursor_state>()
                gorc_cursor_get_state(0L, state.ptr) != GORC_ERR_NOT_SUPPORTED
            }
        if (supported) CinteropEngineCursor else null
    }

    override fun displays(): List<EngineDisplay>? =
        memScoped {
            val displays = allocArray<gorc_display_info>(MAX_DISPLAYS)
            val count = alloc<size_tVar>()
            val result = gorc_display_list(displays, MAX_DISPLAYS.convert(), count.ptr)
            if (result == GORC_ERR_NOT_SUPPORTED) return@memScoped null
            checkRtcResult(result, "枚举显示器")
            (0 until minOf(count.value.toInt(), MAX_DISPLAYS)).map { i ->
                val display = displays[i]
                EngineDisplay(
                    id = display.id,
                    x = display.x,
                    y = display.y,
                    width = display.width,
                    height = display.height,
                    refreshRate = display.refresh_rate,
                    scalePercent = display.scale_percent,
                    primary = display.primary != 0,
                    name = display.name.toKString(),
                )
            }
        }

    private fun MemScope.callbackTable(): gorc_peer_callbacks {
        val table = alloc<gorc_peer_callbacks>()
        table.on_local_candidate = onLocalCandidate
        table.on_state_changed = onStateChanged
        table.on_path_changed = onPathChanged
        table.on_channel_open = onChannelOpen
        table.on_channel_closed = onChannelClosed
        table.on_channel_message = onChannelMessage
        return table
    }
}

@OptIn(ExperimentalForeignApi::class)
private class CinteropEnginePeer(
    private val peer: CPointer<gorc_peer>,
    private val callbacks: StableRef<EnginePeerCallbacks>,
) : EnginePeer {
    private val guard =
        HandleGuard {
            gorc_peer_destroy(peer)
            callbacks.dispose()
        }

    override fun createOffer(): String = guard.use { takeString("生成 offer") { out -> gorc_peer_create_offer(peer, out) } }

    override fun createAnswer(offer: String): String =
        guard.use { takeString("生成 answer") { out -> gorc_peer_create_answer(peer, offer, out) } }

    override fun setRemoteAnswer(answer: String) {
        guard.use { checkRtcResult(gorc_peer_set_remote_answer(peer, answer), "设置 answer") }
    }

    override fun addRemoteCandidate(
        candidate: String,
        mid: String,
    ) {
        guard.use { checkRtcResult(gorc_peer_add_remote_candidate(peer, candidate, mid), "添加对端候选") }
    }

    override fun remoteFingerprint(): String? =
        guard.use {
            memScoped {
                val out = alloc<CPointerVar<ByteVar>>()
                val result = gorc_peer_remote_fingerprint(peer, out.ptr)
                val value = out.value
                try {
                    if (result == GORC_ERR_NOT_FOUND) return@memScoped null
                    checkRtcResult(result, "读取对端指纹")
                    value?.toKString()
                } finally {
                    gorc_free(value)
                }
            }
        }

    override fun send(
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    ): Boolean =
        guard.use {
            val flag = if (binary) 1 else 0
            val result =
                if (data.isEmpty()) {
                    gorc_channel_send(peer, channelId, null, 0u, flag)
                } else {
                    data.usePinned { gorc_channel_send(peer, channelId, it.addressOf(0).reinterpret(), data.size.convert(), flag) }
                }
            if (result == GORC_ERR_NOT_CONNECTED) return@use false
            checkRtcResult(result, "数据通道 $channelId 发送")
            true
        }

    override fun bufferedAmount(channelId: Int): Long =
        guard.use {
            memScoped {
                val out = alloc<size_tVar>()
                checkRtcResult(gorc_channel_buffered_amount(peer, channelId, out.ptr), "读取发送缓冲")
                out.value.toLong()
            }
        }

    override fun startVideoSender(config: EngineVideoSenderConfig) {
        guard.use {
            memScoped {
                val nativeConfig = alloc<gorc_video_sender_config>()
                nativeConfig.source = config.source
                nativeConfig.max_long_side = config.maxLongSide
                nativeConfig.fps = config.fps
                nativeConfig.bitrate_kbps = config.bitrateKbps
                nativeConfig.show_cursor = if (config.showCursor) 1 else 0
                checkRtcResult(gorc_video_sender_start(peer, nativeConfig.ptr), "开始视频发送")
            }
        }
    }

    override fun stopVideoSender() {
        guard.use { checkRtcResult(gorc_video_sender_stop(peer), "停止视频发送") }
    }

    override fun requestKeyframe() {
        guard.use { checkRtcResult(gorc_video_sender_request_keyframe(peer), "请求关键帧") }
    }

    override fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    ) {
        guard.use { checkRtcResult(gorc_video_sender_set_target(peer, maxLongSide, fps, bitrateKbps), "调整视频发送") }
    }

    override fun videoSenderState(): EngineVideoSenderState? =
        guard.use {
            memScoped {
                val state = alloc<gorc_video_sender_state>()
                val result = gorc_video_sender_get_state(peer, state.ptr)
                if (result == GORC_ERR_INVALID_STATE) return@memScoped null
                checkRtcResult(result, "读取视频发送状态")
                EngineVideoSenderState(
                    sourceWidth = state.source_width,
                    sourceHeight = state.source_height,
                    refreshRate = state.refresh_rate,
                    width = state.width,
                    height = state.height,
                    fps = state.fps,
                    bitrateKbps = state.bitrate_kbps,
                )
            }
        }

    override fun selectVideoSenderDisplay(displayId: Long) {
        guard.use { checkRtcResult(gorc_video_sender_select_display(peer, displayId), "切换采集的显示器") }
    }

    override fun showVideoSenderCursor(show: Boolean) {
        guard.use { checkRtcResult(gorc_video_sender_show_cursor(peer, if (show) 1 else 0), "切换画面里的光标") }
    }

    override fun startVideoReceiver(renderTarget: Long) {
        guard.use { checkRtcResult(gorc_video_receiver_start(peer, renderTarget.toCPointer<CPointed>()), "开始视频接收") }
    }

    override fun stopVideoReceiver() {
        guard.use { checkRtcResult(gorc_video_receiver_stop(peer), "停止视频接收") }
    }

    override fun enableAudio() {
        guard.use { checkRtcResult(gorc_audio_enable(peer), "启用声音") }
    }

    override fun startAudioSender(tone: Boolean) {
        guard.use {
            checkRtcResult(gorc_audio_sender_start(peer, if (tone) GORC_AUDIO_SOURCE_TONE else GORC_AUDIO_SOURCE_SYSTEM), "开始发送声音")
        }
    }

    override fun stopAudioSender() {
        guard.use { checkRtcResult(gorc_audio_sender_stop(peer), "停止发送声音") }
    }

    override fun startAudioReceiver(discard: Boolean) {
        guard.use {
            checkRtcResult(gorc_audio_receiver_start(peer, if (discard) GORC_AUDIO_OUTPUT_DISCARD else GORC_AUDIO_OUTPUT_DEVICE), "开始播放声音")
        }
    }

    override fun stopAudioReceiver() {
        guard.use { checkRtcResult(gorc_audio_receiver_stop(peer), "停止播放声音") }
    }

    override fun audioStats(): EngineAudioStats =
        guard.use {
            memScoped {
                val stats = alloc<gorc_audio_stats>()
                checkRtcResult(gorc_audio_get_stats(peer, stats.ptr), "读取声音统计")
                EngineAudioStats(
                    packetsSent = stats.packets_sent.toLong(),
                    packetsReceived = stats.packets_received.toLong(),
                    packetsLost = stats.packets_lost.toLong(),
                    framesConcealed = stats.frames_concealed.toLong(),
                    bufferMillis = stats.buffer_ms,
                    peakPermille = stats.peak_permille,
                )
            }
        }

    override fun videoStats(): EngineVideoStats =
        guard.use {
            memScoped {
                val stats = alloc<gorc_video_stats>()
                checkRtcResult(gorc_video_get_stats(peer, stats.ptr), "读取视频统计")
                EngineVideoStats(
                    framesSent = stats.frames_sent.toLong(),
                    keyframesSent = stats.keyframes_sent.toLong(),
                    framesReceived = stats.frames_received.toLong(),
                    framesDecoded = stats.frames_decoded.toLong(),
                    framesDropped = stats.frames_dropped.toLong(),
                    width = stats.width,
                    height = stats.height,
                )
            }
        }

    override fun videoLatency(): EngineVideoLatency =
        guard.use {
            memScoped {
                val latency = alloc<gorc_video_latency>()
                checkRtcResult(gorc_video_get_latency(peer, latency.ptr), "读取延迟统计")
                EngineVideoLatency(latency.samples, latency.p50_us, latency.p95_us)
            }
        }

    override fun videoDetails(): EngineVideoDetails =
        guard.use {
            memScoped {
                val details = alloc<gorc_video_details>()
                checkRtcResult(gorc_video_get_details(peer, details.ptr), "读取编解码细节")
                EngineVideoDetails(
                    encoderKind = details.encoder_kind,
                    encoderName = details.encoder_name.toKString(),
                    encoderMicros = details.encoder_us,
                    decoderKind = details.decoder_kind,
                    decoderName = details.decoder_name.toKString(),
                    bytesReceived = details.bytes_received.toLong(),
                )
            }
        }

    override fun networkState(): EngineNetworkState? =
        guard.use {
            memScoped {
                val network = alloc<gorc_network_state>()
                val result = gorc_peer_get_network(peer, network.ptr)
                if (result == GORC_ERR_NOT_FOUND || result == GORC_ERR_INVALID_STATE) return@memScoped null
                checkRtcResult(result, "读取网络状况")
                EngineNetworkState(network.available_kbps, network.rtt_ms, network.loss_permille)
            }
        }

    override fun destroy() = guard.close()

    /** 引擎分配的字符串：转成 Kotlin 字符串后立即用 gorc_free 释放。 */
    private inline fun takeString(
        operation: String,
        call: (CPointer<CPointerVar<ByteVar>>) -> Int,
    ): String =
        memScoped {
            val out = alloc<CPointerVar<ByteVar>>()
            val result = call(out.ptr)
            val value = out.value
            try {
                checkRtcResult(result, operation)
                checkNotNull(value?.toKString()) { "引擎没有返回 $operation 的结果" }
            } finally {
                gorc_free(value)
            }
        }
}

internal actual fun platformEngineRtc(): EngineRtc? = CinteropEngineRtc

// 以下回调在引擎线程上触发（Kotlin/Native 自动把外来线程登记到运行时）。异常不能穿过 C 边界，只记录。

@OptIn(ExperimentalForeignApi::class)
private inline fun dispatch(
    user: COpaquePointer?,
    block: (EnginePeerCallbacks) -> Unit,
) {
    val callbacks = user?.asStableRef<EnginePeerCallbacks>()?.get() ?: return
    try {
        block(callbacks)
    } catch (error: Throwable) {
        forwardEngineLog(3, "rtc", "对端连接回调抛出异常：${error::class.simpleName}: ${error.message}")
    }
}

@OptIn(ExperimentalForeignApi::class)
private val onLocalCandidate =
    staticCFunction { user: COpaquePointer?, candidate: CPointer<ByteVar>?, mid: CPointer<ByteVar>? ->
        dispatch(user) { it.onLocalCandidate(candidate?.toKString().orEmpty(), mid?.toKString().orEmpty()) }
    }

@OptIn(ExperimentalForeignApi::class)
private val onStateChanged =
    staticCFunction { user: COpaquePointer?, state: Int -> dispatch(user) { it.onStateChanged(state) } }

@OptIn(ExperimentalForeignApi::class)
private val onPathChanged =
    staticCFunction { user: COpaquePointer?, path: Int -> dispatch(user) { it.onPathChanged(path) } }

@OptIn(ExperimentalForeignApi::class)
private val onChannelOpen =
    staticCFunction { user: COpaquePointer?, channelId: Int -> dispatch(user) { it.onChannelOpen(channelId) } }

@OptIn(ExperimentalForeignApi::class)
private val onChannelClosed =
    staticCFunction { user: COpaquePointer?, channelId: Int -> dispatch(user) { it.onChannelClosed(channelId) } }

/**
 * 从引擎的内存复制 [length] 字节。不用 kotlinx.cinterop 的 readBytes：它逐字节搬，调试版在手机上每秒只有 2 MB，传文件全卡在这里。
 */
@OptIn(ExperimentalForeignApi::class)
internal fun CPointer<UByteVar>.copyBytes(length: Int): ByteArray {
    val bytes = ByteArray(length)
    if (length > 0) bytes.usePinned { memcpy(it.addressOf(0), this, length.convert()) }
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
private val onChannelMessage =
    staticCFunction { user: COpaquePointer?, channelId: Int, data: CPointer<UByteVar>?, length: size_t, binary: Int ->
        dispatch(user) {
            val bytes = if (data == null || length == 0uL) ByteArray(0) else data.copyBytes(length.toInt())
            it.onChannelMessage(channelId, bytes, binary != 0)
        }
    }

@OptIn(ExperimentalForeignApi::class)
private object CinteropEngineInput : EngineInput {
    override fun permission(request: Boolean): Boolean = gorc_input_permission(if (request) 1 else 0) == 1

    override fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Int = gorc_input_pointer(x, y, buttons)

    override fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Int = gorc_input_wheel(deltaX, deltaY)

    override fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Int = gorc_input_key(usage, if (pressed) 1 else 0, modifiers)

    override fun text(text: String): Int = gorc_input_text(text)

    override fun reset(): Int = gorc_input_reset()

    override fun setDisplay(displayId: Long): Int = gorc_input_set_display(displayId)

    override fun obstacle(): Int = gorc_input_obstacle()
}

@OptIn(ExperimentalForeignApi::class)
private object CinteropEngineCursor : EngineCursor {
    override fun state(displayId: Long): EngineCursorState? =
        memScoped {
            val state = alloc<gorc_cursor_state>()
            val result = gorc_cursor_get_state(displayId, state.ptr)
            if (result == GORC_ERR_NOT_FOUND) return@memScoped null
            checkRtcResult(result, "读取光标")
            EngineCursorState(state.visible != 0, state.x, state.y, state.shape_id.toLong())
        }

    override fun shape(shapeId: Long): ByteArray? =
        memScoped {
            val buffer = allocArray<UByteVar>(CURSOR_SHAPE_MAX_LENGTH)
            val length = alloc<size_tVar>()
            val result = gorc_cursor_copy_shape(shapeId.toUInt(), buffer, CURSOR_SHAPE_MAX_LENGTH.convert(), length.ptr)
            if (result == GORC_ERR_NOT_FOUND) return@memScoped null
            checkRtcResult(result, "复制光标形状")
            buffer.copyBytes(length.value.toInt())
        }
}
