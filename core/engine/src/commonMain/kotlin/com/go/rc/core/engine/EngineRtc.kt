package com.go.rc.core.engine

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * 原生引擎的对端连接与视频（engine.h 的 `gorc_peer_*`、`gorc_channel_*`、`gorc_video_*`）。
 *
 * 只是 C API 的薄绑定：参数与回调都是基本类型，会话语义（角色、通道规格、链路类型）由 core:rtc 在其上实现。
 * 视频帧不经过这里（ADR-003）：采集、编码、传输、解码与渲染都在引擎内完成，Kotlin 只发控制指令。
 */
interface EngineRtc {
    /** 创建对端连接；回调在引擎线程上触发，实现方只做转发、不得阻塞（docs/02 §4.3）。 */
    fun createPeer(
        config: EnginePeerConfig,
        callbacks: EnginePeerCallbacks,
    ): EnginePeer

    /**
     * 屏幕采集权限：已授权返回 true；[request] 为 true 且未授权时弹出系统授权提示（macOS“屏幕录制”，
     * 授权后通常要重启应用才生效）。不支持被控的平台返回 null。
     */
    fun screenCapturePermission(request: Boolean): Boolean?

    /** 会话真正结束时收回屏幕共享（engine.h 的 `gorc_screen_capture_stop`）；鸿蒙与 Linux 的 Wayland 会话由引擎持有授权，其他平台什么也不做。 */
    fun stopScreenCapture() = Unit

    /** 被控端的输入注入（engine.h 的 `gorc_input_*`）；本平台引擎没有实现时为 null（ADR-023 先做 macOS）。 */
    val input: EngineInput?

    /** 可以采集的显示器（engine.h 的 `gorc_display_list`，主显示器在前）；不支持的平台为 null。 */
    fun displays(): List<EngineDisplay>?

    /** 被控端的光标读取（engine.h 的 `gorc_cursor_*`，docs/04 §7 光标分离）；本平台引擎没有实现时为 null。 */
    val cursor: EngineCursor?

    /** 引擎单调时钟（微秒，engine.h 的 `gorc_clock_now_us`）：与采集时间戳同源，clock-ping/pong 用它。 */
    fun clockMicros(): Long

    /** 隐私屏（engine.h 的 `gorc_privacy_screen_*`，ADR-034）；本系统不能提供时为 null。 */
    val privacyScreen: EnginePrivacyScreen? get() = null

    /** 锁屏（engine.h 的 `gorc_session_lock`）；本系统不能提供时为 null。 */
    val sessionLock: EngineSessionLock? get() = null

    /** 自动解锁（engine.h 的 `gorc_session_*`，ADR-035）；只有 macOS 能做到，其他平台为 null。 */
    val sessionUnlock: EngineSessionUnlock? get() = null

    /** 接着电源时不让电脑自己睡眠（engine.h 的 `gorc_keep_awake_set`，ADR-046），只有桌面做得到；要每隔一阵调用一次。 */
    fun setKeepAwake(enabled: Boolean): Boolean = false

    /** 系统剪贴板变过多少次（engine.h 的 `gorc_clipboard_change_count`，ADR-043），不读取内容；只有桌面说得出来。 */
    fun clipboardChangeCount(): Long? = null

    /** 把文件放进系统剪贴板（engine.h 的 `gorc_clipboard_set_files`，ADR-044），返回有没有写成；只有 macOS 由引擎来写。 */
    fun setClipboardFiles(paths: List<String>): Boolean = false

    /** 能不能采集系统播放的声音（engine.h 的 `gorc_audio_capture_supported`，ADR-045）；不申请权限。 */
    fun audioCaptureSupported(): Boolean = false
}

/** 自动解锁；失败抛 [EngineException]。都会阻塞，不要在界面线程上调用。密码为 UTF-8 字节，引擎不保存。 */
interface EngineSessionUnlock {
    fun isLocked(): Boolean

    /** 点亮屏幕并等显示器可用。 */
    fun wake()

    fun checkPassword(password: ByteArray): Boolean

    /** 锁着时输入密码解锁；没有锁时什么也不做。密码不对返回 false。 */
    fun unlock(password: ByteArray): Boolean
}

/** 锁定当前用户的会话；失败抛 [EngineException]。 */
fun interface EngineSessionLock {
    fun lock()
}

/** 隐私屏；失败抛 [EngineException]。都要等系统更新采集的内容，不要在界面线程上调用。 */
interface EnginePrivacyScreen {
    /** 盖住 [covers] 里的显示器，其余的撤掉；返回时主控端的画面里已经没有它。 */
    fun show(covers: List<EnginePrivacyCover>)

    fun hide()
}

/** 盖住一块显示器的图：[bgra] 为 [width] × [height] × 4 字节，不透明。 */
class EnginePrivacyCover(
    val displayId: Long,
    val width: Int,
    val height: Int,
    val bgra: ByteArray,
)

/**
 * 光标读取（engine.h 的 `gorc_cursor_*`）。[state] 可以以显示器刷新率调用（只读系统状态）；
 * 形状编号变化后用 [shape] 取形状对象（docs/03 §9.4 的格式）。
 */
interface EngineCursor {
    /** 光标相对 [displayId]（0 为主显示器）的状态；显示器不存在时为 null。 */
    fun state(displayId: Long): EngineCursorState?

    /** 编号为 [shapeId] 的形状对象；已不在引擎缓存里时为 null。 */
    fun shape(shapeId: Long): ByteArray?
}

/** engine.h 的 `gorc_audio_stats`；[peakPermille] 为上次读取之后放出来的最大音量。 */
data class EngineAudioStats(
    val packetsSent: Long,
    val packetsReceived: Long,
    val packetsLost: Long,
    val framesConcealed: Long,
    val bufferMillis: Int,
    val peakPermille: Int,
)

/** engine.h 的 `gorc_cursor_state`；[shapeId] 为无符号 32 位编号，0 表示还没有取到形状。 */
data class EngineCursorState(
    val visible: Boolean,
    val x: Int,
    val y: Int,
    val shapeId: Long,
)

/** engine.h 的 `gorc_display_info`（docs/04 §7）。 */
data class EngineDisplay(
    /** macOS 为 CGDirectDisplayID，Windows 为 \\.\DISPLAYn 的 n；0 在调用引擎时表示主显示器。 */
    val id: Long,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val refreshRate: Int,
    val scalePercent: Int,
    val primary: Boolean,
    val name: String,
)

/**
 * 输入注入（engine.h 的 `gorc_input_*`，ADR-023 P3）。坐标是主显示器上的归一化值 0–65535，按钮与修饰键位图
 * 与 RealtimeCodec 相同（docs/03 §9.3）。逐事件调用，返回引擎结果码（0 成功、负数错误）而不抛异常：
 * 调用发生在数据通道回调线程上，单个事件失败不应打断会话。会话授权由调用方检查。
 */
interface EngineInput {
    /** 已授权返回 true；[request] 为 true 且未授权时弹出系统授权提示（macOS“辅助功能”）。 */
    fun permission(request: Boolean): Boolean

    /** 指针移到 (x, y) 并把按钮状态设为 [buttons]；按住按钮时的移动由引擎注入为拖动。 */
    fun pointer(
        x: Int,
        y: Int,
        buttons: Int,
    ): Int

    /** 单位 1/120 格；[deltaY] > 0 向上滚，[deltaX] > 0 向右滚。 */
    fun wheel(
        deltaX: Int,
        deltaY: Int,
    ): Int

    /** [usage] 为 USB HID 键盘页用法码；[modifiers] 为这次按键之后的修饰键位图。 */
    fun key(
        usage: Int,
        pressed: Boolean,
        modifiers: Int,
    ): Int

    /** 直接输入文本（≤ 1024 个 UTF-8 字节），不经本机键盘布局。 */
    fun text(text: String): Int

    /** 抬起仍按着的全部按钮与按键（会话结束时调用）。 */
    fun reset(): Int

    /** 之后的指针坐标映射到 [displayId]（0 为主显示器）；显示器不存在返回 [GORC_ERR_NOT_FOUND]。 */
    fun setDisplay(displayId: Long): Int

    /** 注入的键鼠眼下为什么不起作用，`INPUT_OBSTACLE_*`；系统拦下注入时其他调用照样返回成功。 */
    fun obstacle(): Int
}

/** engine.h 的 `GORC_INPUT_OBSTACLE_*`。 */
const val INPUT_OBSTACLE_ELEVATED_WINDOW = 1
const val INPUT_OBSTACLE_SECURE_DESKTOP = 2
const val INPUT_OBSTACLE_UNRESPONSIVE = 3

/** engine.h 的 `gorc_peer_config`。 */
class EnginePeerConfig(
    /** [PEER_ROLE_CONTROLLER] 或 [PEER_ROLE_CONTROLLED]。 */
    val role: Int,
    val iceServers: List<EngineIceServer>,
    /** [ICE_POLICY_ALL] 或 [ICE_POLICY_RELAY]。 */
    val icePolicy: Int,
    val channels: List<EngineChannelSpec>,
    /** 只在该地址上收集主机候选；null 为所有网卡。只用于诊断与测试（如 "127.0.0.1"）。 */
    val bindAddress: String? = null,
)

/** 一个 STUN/TURN 服务器地址；一组多地址的配置由调用方展开成多个。 */
class EngineIceServer(
    val url: String,
    val username: String? = null,
    val credential: String? = null,
)

/** 一条预协商数据通道；[maxRetransmits] 为 null 表示可靠传输。 */
class EngineChannelSpec(
    val id: Int,
    val label: String,
    val ordered: Boolean,
    val maxRetransmits: Int?,
)

/** 对端连接回调（engine.h 的 `gorc_peer_callbacks`），在引擎线程上触发。 */
interface EnginePeerCallbacks {
    fun onLocalCandidate(
        candidate: String,
        mid: String,
    )

    /** [PEER_STATE_NEW] … [PEER_STATE_CLOSED]。 */
    fun onStateChanged(state: Int)

    /** [PATH_LAN_DIRECT]、[PATH_P2P] 或 [PATH_RELAY]。 */
    fun onPathChanged(path: Int)

    fun onChannelOpen(channelId: Int)

    fun onChannelClosed(channelId: Int)

    /** [binary] 为 false 时 [data] 是 UTF-8 文本。 */
    fun onChannelMessage(
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    )
}

/**
 * 一条原生对端连接。方法线程安全；[destroy] 之后调用其他方法抛 [IllegalStateException]。
 * 失败抛 [EngineException]（错误码见 engine.h）。
 */
interface EnginePeer {
    /** 主控端：生成 offer。 */
    fun createOffer(): String

    /** 被控端：设置远端 offer 并生成 answer。 */
    fun createAnswer(offer: String): String

    /** 主控端：设置 answer。 */
    fun setRemoteAnswer(answer: String)

    /** 远端描述设置前到达的候选由引擎暂存。 */
    fun addRemoteCandidate(
        candidate: String,
        mid: String,
    )

    /** DTLS 握手中对端出示的证书指纹（"sha-256 AB:CD:…"）；握手完成前为 null。 */
    fun remoteFingerprint(): String?

    /** 发送一条消息；通道未打开返回 false。 */
    fun send(
        channelId: Int,
        data: ByteArray,
        binary: Boolean,
    ): Boolean

    fun bufferedAmount(channelId: Int): Long

    /** 被控端：开始推流（可能等待系统枚举显示器，不要在界面线程调用）。 */
    fun startVideoSender(config: EngineVideoSenderConfig)

    fun stopVideoSender()

    fun requestKeyframe()

    /**
     * 被控端：推流中更改长边上限、帧率与码率（≤ 0 保持不变，画质档位，docs/04 §3）。不阻塞；只改码率时直接作用于编码器，
     * 尺寸或帧率变化时引擎重建编码器并出关键帧。未推流时抛 [EngineException]（[GORC_ERR_INVALID_STATE]）。
     */
    fun setVideoSenderTarget(
        maxLongSide: Int,
        fps: Int,
        bitrateKbps: Int,
    )

    /** 被控端推流状态；未推流时为 null。 */
    fun videoSenderState(): EngineVideoSenderState?

    /** 被控端：推流中改为采集 [displayId]（0 为主显示器）；不阻塞。显示器不存在、未推流时抛 [EngineException]。 */
    fun selectVideoSenderDisplay(displayId: Long)

    /** 被控端：推流中切换是否把光标画进画面（主控端本地绘制光标时关掉）；不阻塞。未推流时抛 [EngineException]。 */
    fun showVideoSenderCursor(show: Boolean)

    /** 主控端：开始接收并解码；[renderTarget] 为平台图层指针（macOS 为 CALayer *），0 只解码。已开始时只更换渲染目标。 */
    fun startVideoReceiver(renderTarget: Long)

    fun stopVideoReceiver()

    /** 这条连接带上声音（ADR-045）；要在 [createOffer] / [createAnswer] 之前。 */
    fun enableAudio()

    /** 被控端：开始采集并发送声音；[tone] 为测试用的 440 Hz。可能阻塞几百毫秒。 */
    fun startAudioSender(tone: Boolean)

    fun stopAudioSender()

    /** 主控端：开始播放收到的声音；[discard] 只解码不出声（测试）。 */
    fun startAudioReceiver(discard: Boolean)

    fun stopAudioReceiver()

    fun audioStats(): EngineAudioStats

    fun videoStats(): EngineVideoStats

    /** 主控端：最近 2 秒的“呈现 − 采集”分位数（engine.h 的 `gorc_video_get_latency`，未加时钟偏差）。 */
    fun videoLatency(): EngineVideoLatency

    /** 统计面板用的编解码细节（engine.h 的 `gorc_video_get_details`）。 */
    fun videoDetails(): EngineVideoDetails

    /** 被控端：引擎估计的网络状况（engine.h 的 `gorc_peer_get_network`）；对端还没有回反馈时为 null。 */
    fun networkState(): EngineNetworkState?

    /** 关闭并释放；返回后（在途调用结束后）不再有回调。可以重复调用。 */
    fun destroy()
}

/** engine.h 的 `gorc_video_sender_config`；≤ 0 的数值取引擎默认值（1920、60 fps、12 Mbps）。 */
class EngineVideoSenderConfig(
    /** [VIDEO_SOURCE_SCREEN] 或 [VIDEO_SOURCE_TEST_PATTERN]。 */
    val source: Int = VIDEO_SOURCE_SCREEN,
    val maxLongSide: Int = 0,
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val showCursor: Boolean = true,
)

/** engine.h 的 `gorc_video_sender_state`：采集显示器的原始参数与当前编码参数。 */
data class EngineVideoSenderState(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val refreshRate: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
)

/** engine.h 的 `gorc_network_state`。 */
data class EngineNetworkState(
    val availableKbps: Int,
    val rttMs: Int,
    val lossPermille: Int,
)

/** engine.h 的 `gorc_video_latency`（微秒）。 */
data class EngineVideoLatency(
    val samples: Int,
    val p50Micros: Long,
    val p95Micros: Long,
)

/** engine.h 的 `gorc_video_details`；kind 为 [CODEC_UNKNOWN]、[CODEC_HARDWARE] 或 [CODEC_SOFTWARE]。 */
data class EngineVideoDetails(
    val encoderKind: Int,
    val encoderName: String,
    val encoderMicros: Int,
    val decoderKind: Int,
    val decoderName: String,
    val bytesReceived: Long,
)

/** engine.h 的 `gorc_video_stats`。 */
data class EngineVideoStats(
    val framesSent: Long,
    val keyframesSent: Long,
    val framesReceived: Long,
    val framesDecoded: Long,
    val framesDropped: Long,
    val width: Int,
    val height: Int,
)

const val CODEC_UNKNOWN: Int = 0
const val CODEC_HARDWARE: Int = 1
const val CODEC_SOFTWARE: Int = 2
const val PEER_ROLE_CONTROLLER: Int = 0
const val PEER_ROLE_CONTROLLED: Int = 1
const val ICE_POLICY_ALL: Int = 0
const val ICE_POLICY_RELAY: Int = 1
const val PEER_STATE_NEW: Int = 0
const val PEER_STATE_CLOSED: Int = 5
const val PATH_LAN_DIRECT: Int = 0
const val PATH_P2P: Int = 1
const val PATH_RELAY: Int = 2

/** 一次最多取的显示器数量：再多的显示器桌面也极少见，多出的不列出。 */
internal const val MAX_DISPLAYS: Int = 16

/** engine.h 的 GORC_CURSOR_SHAPE_MAX_LENGTH：8 字节头 + 256 × 256 × 4。 */
internal const val CURSOR_SHAPE_MAX_LENGTH: Int = 8 + 256 * 256 * 4

const val VIDEO_SOURCE_SCREEN: Int = 0
const val VIDEO_SOURCE_TEST_PATTERN: Int = 1

/** engine.h 中传输与媒体的错误码（从 -20 起）。 */
const val GORC_ERR_NOT_CONNECTED: Int = -20
const val GORC_ERR_PERMISSION_DENIED: Int = -21
const val GORC_ERR_INVALID_STATE: Int = -22

/** 加载引擎并返回对端连接绑定；Web 返回 null。 */
fun Engines.loadRtc(): EngineRtc? {
    load() ?: return null
    return platformEngineRtc()
}

/** 平台实现：JNI（Android、桌面）或 cinterop（iOS、鸿蒙）；没有原生引擎的平台返回 null。 */
internal expect fun platformEngineRtc(): EngineRtc?

/** 传输与媒体错误码的说明；其余交给 [checkEngineResult]。 */
internal fun checkRtcResult(
    result: Int,
    operation: String,
): Int {
    val reason =
        when (result) {
            GORC_ERR_NOT_CONNECTED -> "连接或通道未打开"
            GORC_ERR_PERMISSION_DENIED -> "系统权限未授予"
            GORC_ERR_INVALID_STATE -> "调用顺序不对"
            else -> return checkEngineResult(result, operation)
        }
    throw EngineException(result, "$operation 失败：$reason（$result）")
}

/**
 * 原生句柄的引用计数：持有者 1 + 在途调用数。[close] 去掉持有者引用并拒绝新调用，计数归零时才真正释放，
 * 所以别的线程上正在进行的调用不会用到已释放的句柄，也不用加锁等待。
 */
@OptIn(ExperimentalAtomicApi::class)
internal class HandleGuard(
    private val release: () -> Unit,
) {
    private val state = AtomicInt(1)

    fun <T> use(block: () -> T): T {
        while (true) {
            val current = state.load()
            check((current and CLOSED) == 0) { "对端连接已关闭" }
            if (state.compareAndSet(current, current + 1)) break
        }
        try {
            return block()
        } finally {
            if (state.addAndFetch(-1) == CLOSED) release()
        }
    }

    fun close() {
        while (true) {
            val current = state.load()
            if ((current and CLOSED) != 0) return
            val next = (current - 1) or CLOSED
            if (state.compareAndSet(current, next)) {
                if (next == CLOSED) release()
                return
            }
        }
    }

    private companion object {
        const val CLOSED = 1 shl 30
    }
}
