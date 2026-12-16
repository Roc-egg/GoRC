package com.go.rc.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 视频编码格式；只使用平台硬件编解码能做到低延迟的两种（ADR-006）。 */
@Serializable
enum class VideoCodec(
    /** MediaCodec / OH_AVCodec 使用的 MIME 类型。 */
    val mimeType: String,
    /** SDP rtpmap 中的编码名。 */
    val rtpName: String,
) {
    @SerialName("h265")
    H265("video/hevc", "H265"),

    @SerialName("h264")
    H264("video/avc", "H264"),
}

/** 某一端对某种编码的支持情况；[hardware] 为 false 表示只能软件编解码。 */
@Serializable
data class CodecSupport(
    val codec: VideoCodec,
    val hardware: Boolean,
)

/** 用户在设置里选择的编码偏好。 */
@Serializable
enum class CodecPreference {
    /** 双端都有硬件支持时优先 H.265，否则 H.264；默认值。 */
    @SerialName("auto")
    AUTO,

    /** 只要双端能编解码就用 H.265，哪怕一端是软件实现。 */
    @SerialName("h265")
    H265,

    /** 只要双端能编解码就用 H.264。 */
    @SerialName("h264")
    H264,
}

/** 会话建立时按偏好与双端能力选择编码格式。 */
object CodecNegotiation {
    /**
     * 选择被控端编码、主控端解码都支持的格式；双方没有任何共同格式时返回 null。
     *
     * 自动模式只在双端都是硬件实现时选 H.265：软件 HEVC 编解码在高分辨率下的延迟和功耗不可接受。
     * 用户强制的格式双端不支持时退回另一种，界面需要提示实际使用的格式。
     */
    fun select(
        preference: CodecPreference,
        encoders: Set<CodecSupport>,
        decoders: Set<CodecSupport>,
    ): VideoCodec? {
        fun supportedByBoth(
            codec: VideoCodec,
            hardwareOnly: Boolean,
        ): Boolean {
            fun Set<CodecSupport>.has() = any { it.codec == codec && (!hardwareOnly || it.hardware) }
            return encoders.has() && decoders.has()
        }

        val plan: List<Pair<VideoCodec, Boolean>> =
            when (preference) {
                CodecPreference.AUTO -> {
                    listOf(
                        VideoCodec.H265 to true,
                        VideoCodec.H264 to true,
                        VideoCodec.H264 to false,
                        VideoCodec.H265 to false,
                    )
                }

                CodecPreference.H265 -> {
                    listOf(VideoCodec.H265 to false, VideoCodec.H264 to false)
                }

                CodecPreference.H264 -> {
                    listOf(VideoCodec.H264 to false, VideoCodec.H265 to false)
                }
            }
        return plan.firstOrNull { (codec, hardwareOnly) -> supportedByBoth(codec, hardwareOnly) }?.first
    }
}
