package com.go.rc.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 用户可选的画质档位（docs/01-product-design.md §6，参数与降级顺序见 docs/04-media-and-latency.md §3）。
 *
 * 档位只表达取舍偏好；实际分辨率、帧率和码率由会话中的画质策略按网络估计实时计算。
 */
@Serializable
enum class QualityMode {
    /** 默认档位：按网络与设备能力在清晰和流畅之间平衡，网络变差时分辨率与帧率交替下调。 */
    @SerialName("auto")
    AUTO,

    /** 流畅优先：限制分辨率与码率上限换取高帧率和低排队延迟，网络变差时先降分辨率，帧率不低于 30。 */
    @SerialName("smooth")
    SMOOTH,

    /** 原画优先：始终保持被控端原始分辨率，网络变差时先降帧率，再由编码器提高量化参数。 */
    @SerialName("original")
    ORIGINAL,
}

/** 用户在帧率上限里可选的值；[FOLLOW_DISPLAY] 表示跟随被控端屏幕刷新率。 */
object FrameRateLimit {
    /** 跟随被控端屏幕刷新率。 */
    const val FOLLOW_DISPLAY = 0

    /** 设置页列出的帧率上限选项，单位 fps。 */
    val OPTIONS: List<Int> = listOf(30, 60, 90, 120, 144, FOLLOW_DISPLAY)

    /** 默认上限：多数显示器与网络都能稳定支撑的 60 fps。 */
    const val DEFAULT = 60
}
