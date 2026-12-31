package com.go.rc.core.protocol

import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.CodecSupport
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.VideoCodec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** `gorc-control` 数据通道上的 JSON 消息（docs/03-protocol-and-security.md §9.2）。 */
@Serializable
sealed interface ControlMessage {
    /** 通道打开后双方各发一次：平台、编解码能力和（被控端的）显示器列表。 */
    @Serializable
    @SerialName("caps")
    data class Capabilities(
        val platform: DevicePlatform,
        val encoders: List<CodecSupport> = emptyList(),
        val decoders: List<CodecSupport> = emptyList(),
        val displays: List<DisplayInfo> = emptyList(),
        /** 主控端屏幕刷新率，被控端据此限制帧率，避免发出看不到的帧。 */
        val displayRefreshRate: Int? = null,
        /**
         * 主控端在本地绘制被控端的光标（收 `gorc-cursor` 与光标形状）：被控端据此不再把光标画进画面并开始发光标位置。
         * 旧版本没有这个字段，按 false 处理（docs/04 §7 光标分离）。
         */
        val drawsCursor: Boolean = false,
        /** 被控端支持在会话中另建一条直连、收到 [SwitchLink] 后换过去（ADR-033）；旧版本没有这个字段，主控端就不去试。 */
        val switchesLink: Boolean = false,
        /** 能经 `gorc-file` 收发文件（ADR-041）：会话授予了 file 权限，本机也支持。旧版本没有这个字段。 */
        val files: Boolean = false,
        /**
         * 能把对方复制的图片写进本机剪贴板（ADR-043），也表示会逐块确认收到的剪贴板内容、接受光标形状插在中间（docs/03 §9.4）。
         * 会话授予了 clipboard 才会是 true；旧版本没有这个字段。
         */
        val clipboardImages: Boolean = false,
        /** 能经剪贴板收发文件（ADR-044）：会话同时授予了 clipboard 与 file，本机也支持。旧版本没有这个字段。 */
        val clipboardFiles: Boolean = false,
    ) : ControlMessage

    /** 主控端：要不要被控端的声音（ADR-045）；没有授予 audio 时忽略。 */
    @Serializable
    @SerialName("audio")
    data class SetAudio(
        val on: Boolean,
    ) : ControlMessage

    /** 被控端：声音采集的情况，收到 [SetAudio] 后与变化时发。旧版本不发，主控端就不显示喇叭。 */
    @Serializable
    @SerialName("audio-state")
    data class AudioState(
        val state: AudioStateKind,
    ) : ControlMessage

    /**
     * 被控端：剪贴板变成了不经 `gorc-aux` 同步的内容（docs/03 §9.2）。[items] 为 0 表示不是文件：主控端只用知道对方的剪贴板
     * 比本机的新。只发给声明了 `clipboardFiles` 的主控端。
     */
    @Serializable
    @SerialName("clipboard-files")
    data class ClipboardFiles(
        /** 这次复制的编号，取的时候带上（`fetch` 的 clipboard）。 */
        val copy: Long,
        val items: Int,
        /** 第一项的名字，只供显示。 */
        val name: String = "",
        /** 总大小；文件太多、来不及算时为 null。 */
        val bytes: Long? = null,
    ) : ControlMessage

    /** 主控端切换画质档位、帧率上限或编码偏好；[maxFps] 为 0 表示跟随被控端屏幕。 */
    @Serializable
    @SerialName("quality")
    data class SetQuality(
        val mode: QualityMode,
        val maxFps: Int,
        val codec: CodecPreference,
    ) : ControlMessage

    /** 被控端显示器变化（插拔、分辨率改变）时推送。 */
    @Serializable
    @SerialName("displays")
    data class DisplayList(
        val displays: List<DisplayInfo>,
        val active: Int,
    ) : ControlMessage

    /** 主控端切换要观看的显示器。 */
    @Serializable
    @SerialName("select-display")
    data class SelectDisplay(
        val index: Int,
    ) : ControlMessage

    /** 时钟对齐：主控端发 t0，被控端回 t1（收到时刻）与 t2（发出时刻），用于估算时钟差与端到端延迟。 */
    @Serializable
    @SerialName("clock-ping")
    data class ClockPing(
        val t0: Long,
    ) : ControlMessage

    @Serializable
    @SerialName("clock-pong")
    data class ClockPong(
        val t0: Long,
        val t1: Long,
        val t2: Long,
    ) : ControlMessage

    /** 被控端当前实际的编码参数，主控端统计浮层显示。 */
    @Serializable
    @SerialName("video-state")
    data class VideoState(
        val codec: VideoCodec,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateKbps: Int,
    ) : ControlMessage

    /**
     * 被控端推流时每秒发一次，主控端统计浮层显示：画面卡顿时能看出是画面本来就没动、编码跟不上，还是网络的问题。
     * 旧版本不认识，直接忽略。
     */
    @Serializable
    @SerialName("stream-stats")
    data class StreamStats(
        /** 这一秒编出并发送的帧数；画面没有变化时不编新帧，所以可以远低于目标帧率。 */
        val encodedFps: Int,
        /** 每帧“采集 → 编码完成”的中位数。 */
        val encodeMicros: Int? = null,
        /** 编码由显卡（或专用电路）完成为 true，CPU 完成为 false，系统不说明为 null。 */
        val hardware: Boolean? = null,
        /** 编码器名称，由系统或驱动报告。 */
        val encoder: String? = null,
        /** 估计的可用带宽；主控端不回传输层反馈时没有。 */
        val availableKbps: Int? = null,
        /** 丢包率（千分比，重传之前）。 */
        val lossPermille: Int? = null,
    ) : ControlMessage

    /**
     * 被控端屏幕采集的状态：控制通道打开时发一次，之后变化时再发。不是 streaming 时主控端在画面区说明原因，
     * 而不是只给一块黑屏（最常见的是被控端没有“屏幕录制”权限）。旧版本不发，主控端照旧等画面。
     */
    @Serializable
    @SerialName("capture-state")
    data class CaptureState(
        val state: CaptureStateKind,
    ) : ControlMessage

    /**
     * 被控端收到的键鼠眼下起不起作用：控制通道打开后发一次，之后变化时再发。Windows 拦下注入时不报错，
     * 主控端只会觉得“没反应”，要把原因说出来。旧版本不认识，直接忽略。
     */
    @Serializable
    @SerialName("input-state")
    data class InputState(
        val obstacle: InputObstacle,
    ) : ControlMessage

    /**
     * 被控端的隐私屏（ADR-034）：控制通道打开时发一次，之后变化时再发。[available] 为本机主人在设置里打开了它，
     * 主控端据此显示临时开关；[active] 为现在盖着。旧版本不发，主控端就不显示。
     */
    @Serializable
    @SerialName("privacy-state")
    data class PrivacyState(
        val available: Boolean,
        val active: Boolean,
    ) : ControlMessage

    /** 主控端临时撤掉或重新盖上隐私屏；被控端的主人没有在设置里打开时忽略——不能由对方盖住本机的屏幕。 */
    @Serializable
    @SerialName("privacy-screen")
    data class SetPrivacyScreen(
        val on: Boolean,
    ) : ControlMessage

    /** 主控端在并行建好的直连上发出：之后画面与输入都走这条连接，原来的（中继）连接作废（ADR-033）。 */
    @Serializable
    @SerialName("switch-link")
    data object SwitchLink : ControlMessage

    /** 被控端用户在会话中调整了授权。 */
    @Serializable
    @SerialName("permissions")
    data class PermissionsChanged(
        val granted: Set<SessionPermission>,
    ) : ControlMessage
}

/** [ControlMessage.CaptureState] 的取值。 */
@Serializable
enum class CaptureStateKind {
    @SerialName("streaming")
    STREAMING,

    /** 没有系统的屏幕录制权限（macOS），被控端已弹出授权；允许后对方要重启应用。 */
    @SerialName("permission-required")
    PERMISSION_REQUIRED,

    /** 被控端的平台还不能共享屏幕。 */
    @SerialName("unsupported")
    UNSUPPORTED,

    @SerialName("failed")
    FAILED,
}

/** [ControlMessage.InputState] 的取值：注入的键鼠为什么不起作用。 */
@Serializable
enum class InputObstacle {
    @SerialName("none")
    NONE,

    /** 前台窗口以管理员身份运行，系统不让权限较低的 GoRC 操作（Windows 的 UIPI），连光标也移不动。 */
    @SerialName("elevated-window")
    ELEVATED_WINDOW,

    /** 被控端正在锁屏或显示系统确认（Windows 的 UAC）。 */
    @SerialName("secure-desktop")
    SECURE_DESKTOP,

    /** 注入了移动，光标却没有动，原因不明。 */
    @SerialName("unresponsive")
    UNRESPONSIVE,
}

/** 被控端的一块显示器。 */
@Serializable
data class DisplayInfo(
    val index: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRate: Int,
    /** 系统缩放比例，例如 Retina 为 2.0。 */
    val scale: Float,
    val primary: Boolean,
)

/** 被控端声音采集的情况（ADR-045）。 */
@Serializable
enum class AudioStateKind {
    @SerialName("playing")
    PLAYING,

    /** 主控端没有要。 */
    @SerialName("off")
    OFF,

    /** 要在那台设备上先允许（macOS 的屏幕录制、Android 的录制音频）；允许后自动开始。 */
    @SerialName("permission-required")
    PERMISSION_REQUIRED,

    /** 那个系统不让应用采集播放的声音。 */
    @SerialName("unsupported")
    UNSUPPORTED,

    /** 暂时没能开始（多半是没有声音设备），会自动再试。 */
    @SerialName("failed")
    FAILED,
}
