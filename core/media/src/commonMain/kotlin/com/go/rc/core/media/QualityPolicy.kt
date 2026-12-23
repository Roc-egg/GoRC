package com.go.rc.core.media

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.VideoCodec
import kotlin.math.roundToInt

/** 被控端当前观看显示器的原始参数。 */
data class VideoSourceInfo(
    val width: Int,
    val height: Int,
    val refreshRate: Int,
)

/** 原生引擎带宽估计器（TWCC 反馈 + 延迟梯度/丢包混合估计）给出的网络状况。 */
data class NetworkEstimate(
    val availableKbps: Int,
    val rttMs: Int,
    val lossRate: Double,
)

/**
 * 还没有带宽估计时按链路类型假定的网络状况（docs/04 §3.6）：刚连上、对方的反馈还没到，或对方是不回反馈的旧版本。
 * 取各类链路上通常能稳定承受的值，与引擎估计的起点相同：
 * - 局域网 30 Mbps：5 GHz Wi-Fi 也留有余量，同时让“自动”在局域网保持 2880×1800 这类高分屏的原始分辨率；
 * - P2P 6 Mbps、中继 4 Mbps：与拥塞控制的起始码率相同（docs/04 §4 第 7 条），不超过常见的家庭上行带宽。
 */
object AssumedNetwork {
    const val LAN_KBPS = 30_000
    const val P2P_KBPS = 6_000
    const val RELAY_KBPS = 4_000

    fun estimate(path: ConnectionPath): NetworkEstimate =
        when (path) {
            ConnectionPath.LAN_DIRECT -> NetworkEstimate(LAN_KBPS, rttMs = 0, lossRate = 0.0)
            ConnectionPath.P2P -> NetworkEstimate(P2P_KBPS, rttMs = 0, lossRate = 0.0)
            ConnectionPath.RELAY -> NetworkEstimate(RELAY_KBPS, rttMs = 0, lossRate = 0.0)
        }
}

/** 用户与主控端施加的上限。 */
data class QualityLimits(
    /** 帧率上限；[FrameRateLimit.FOLLOW_DISPLAY] 表示不限制。 */
    val maxFps: Int = FrameRateLimit.DEFAULT,
    /** 用户设置的码率上限，null 表示不限制。 */
    val maxBitrateKbps: Int? = null,
    /** 主控端屏幕刷新率，高于它的帧主控端显示不出来。 */
    val viewerRefreshRate: Int? = null,
)

/** 交给编码器的目标参数。 */
data class EncoderTarget(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
)

/**
 * 画质策略：按档位、编码、链路和带宽估计计算编码目标（docs/04-media-and-latency.md §3）。
 *
 * 每个档位有一条降级阶梯，每级是（相对基准尺寸的缩放, 帧率）。用“每像素比特数”估算一级所需码率，
 * 取预算内能承受的第一级；都承受不了时取最后一级，由编码器在码率预算内提高量化参数。
 * 这里是无状态的纯函数；防抖（降级立即生效、升级需持续富余）由 [QualityController] 负责。
 */
object QualityPolicy {
    /** 任何情况下的码率下限，低于它画面已不可用。 */
    const val MIN_BITRATE_KBPS = 300

    /** 只使用估计带宽的 90%，给音频、数据通道和突发关键帧留余量。 */
    const val BANDWIDTH_HEADROOM = 0.9

    private class Step(
        val scale: Double,
        val fps: Int,
    )

    private class Preset(
        /** 基准尺寸的长边上限，null 表示保持原始分辨率。 */
        val maxLongEdge: Int?,
        val bitrateCapKbps: Int,
        /** 在编码格式基础每像素比特数上的倍数；原画档要求更清晰的文字边缘。 */
        val bitsPerPixelFactor: Double,
        /** 码率超过该级所需码率的倍数后画质提升不明显，不再多给，减少大帧排队。 */
        val saturation: Double,
        val ladder: (fps: Int) -> List<Step>,
    )

    /** 编码格式的基础每像素每帧比特数，按桌面内容（文字、界面为主）的经验值取。 */
    fun baseBitsPerPixel(codec: VideoCodec): Double =
        when (codec) {
            VideoCodec.H265 -> 0.05
            VideoCodec.H264 -> 0.08
        }

    fun decide(
        mode: QualityMode,
        codec: VideoCodec,
        source: VideoSourceInfo,
        limits: QualityLimits,
        network: NetworkEstimate,
        path: ConnectionPath,
    ): EncoderTarget {
        require(source.width > 0 && source.height > 0 && source.refreshRate > 0) { "非法视频源：$source" }
        val preset = preset(mode, path)
        val fps = targetFps(source, limits)

        val longEdge = maxOf(source.width, source.height)
        val baseScale = preset.maxLongEdge?.let { minOf(1.0, it.toDouble() / longEdge) } ?: 1.0
        val baseWidth = source.width * baseScale
        val baseHeight = source.height * baseScale

        val budgetKbps = budgetKbps(preset, limits, network)
        val bitsPerPixel = baseBitsPerPixel(codec) * preset.bitsPerPixelFactor

        fun requiredKbps(step: Step): Double = baseWidth * step.scale * baseHeight * step.scale * step.fps * bitsPerPixel / 1000

        val ladder = preset.ladder(fps).distinctBy { it.scale to it.fps }
        val chosen = ladder.firstOrNull { requiredKbps(it) <= budgetKbps } ?: ladder.last()
        val bitrate =
            minOf(budgetKbps.toDouble(), requiredKbps(chosen) * preset.saturation)
                .roundToInt()
                .coerceAtLeast(MIN_BITRATE_KBPS)

        return EncoderTarget(
            width = evenDimension(baseWidth * chosen.scale),
            height = evenDimension(baseHeight * chosen.scale),
            fps = chosen.fps,
            bitrateKbps = bitrate,
        )
    }

    /** 保持 [width]×[height] @ [fps] 不变时应给的码率：预算以内，不超过该级别的饱和码率（画质控制器在防抖期间用）。 */
    fun bitrateFor(
        width: Int,
        height: Int,
        fps: Int,
        mode: QualityMode,
        codec: VideoCodec,
        limits: QualityLimits,
        network: NetworkEstimate,
        path: ConnectionPath,
    ): Int {
        val preset = preset(mode, path)
        val saturated = requiredKbps(width, height, fps, mode, codec, path) * preset.saturation
        return minOf(budgetKbps(preset, limits, network).toDouble(), saturated).roundToInt().coerceAtLeast(MIN_BITRATE_KBPS)
    }

    /** 一个级别所需的码率（docs/04 §3.1）。 */
    fun requiredKbps(
        width: Int,
        height: Int,
        fps: Int,
        mode: QualityMode,
        codec: VideoCodec,
        path: ConnectionPath,
    ): Double = width.toDouble() * height * fps * baseBitsPerPixel(codec) * preset(mode, path).bitsPerPixelFactor / 1000

    private fun budgetKbps(
        preset: Preset,
        limits: QualityLimits,
        network: NetworkEstimate,
    ): Int =
        listOfNotNull(
            (network.availableKbps * BANDWIDTH_HEADROOM).toInt(),
            preset.bitrateCapKbps,
            limits.maxBitrateKbps,
        ).min().coerceAtLeast(MIN_BITRATE_KBPS)

    /** 目标帧率：被控端刷新率、用户上限与主控端刷新率三者取小。 */
    fun targetFps(
        source: VideoSourceInfo,
        limits: QualityLimits,
    ): Int {
        val userLimit = limits.maxFps.takeIf { it != FrameRateLimit.FOLLOW_DISPLAY } ?: Int.MAX_VALUE
        val viewerLimit = limits.viewerRefreshRate ?: Int.MAX_VALUE
        return minOf(source.refreshRate, userLimit, viewerLimit).coerceAtLeast(1)
    }

    private fun preset(
        mode: QualityMode,
        path: ConnectionPath,
    ): Preset =
        when (mode) {
            // 流畅：1080p 基准、码率上限低，网络变差先降分辨率，帧率守住 30。
            QualityMode.SMOOTH -> {
                Preset(
                    maxLongEdge = 1920,
                    bitrateCapKbps = 20_000,
                    bitsPerPixelFactor = 1.0,
                    saturation = 2.0,
                ) { f ->
                    val floor = minOf(f, 30)
                    listOf(
                        Step(1.0, f),
                        Step(0.75, f),
                        Step(0.5, f),
                        Step(0.375, f),
                        Step(0.375, floor),
                        Step(0.25, floor),
                    )
                }
            }

            // 自动：局域网保持原始分辨率，公网以 1440p 为基准；分辨率与帧率交替下调。
            QualityMode.AUTO -> {
                Preset(
                    maxLongEdge = if (path == ConnectionPath.LAN_DIRECT) null else 2560,
                    bitrateCapKbps = if (path == ConnectionPath.LAN_DIRECT) 60_000 else 40_000,
                    bitsPerPixelFactor = 1.0,
                    saturation = 3.0,
                ) { f ->
                    listOf(
                        Step(1.0, f),
                        Step(0.75, f),
                        Step(0.75, minOf(f, 30)),
                        Step(0.5, minOf(f, 30)),
                        Step(0.5, minOf(f, 20)),
                        Step(0.375, minOf(f, 15)),
                    )
                }
            }

            // 原画：永不缩放，只降帧率；最后一级仍不够时由编码器提高量化参数。
            QualityMode.ORIGINAL -> {
                Preset(
                    maxLongEdge = null,
                    bitrateCapKbps = 80_000,
                    bitsPerPixelFactor = 1.5,
                    saturation = 4.0,
                ) { f -> listOf(f, 45, 30, 20, 15, 10).map { Step(1.0, minOf(f, it)) } }
            }
        }

    /** 硬件编码器要求宽高为偶数；最小 2。 */
    private fun evenDimension(value: Double): Int = (value.roundToInt() and 1.inv()).coerceAtLeast(2)
}
