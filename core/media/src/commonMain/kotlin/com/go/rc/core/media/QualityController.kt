package com.go.rc.core.media

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.VideoCodec

/** 决定编码目标的条件，除网络状况之外：任何一项变化（切换档位、换显示器、链路切换）都立即按新条件重算，不受防抖限制。 */
data class QualityRequest(
    val mode: QualityMode,
    val codec: VideoCodec,
    val source: VideoSourceInfo,
    val limits: QualityLimits,
    val path: ConnectionPath,
)

/**
 * 画质控制器（docs/04 §3.5）：约每 200 ms 用最新的网络估计调用 [update]，在 [QualityPolicy] 的结果上做防抖。
 *
 * - 降级立即生效；升级要估计带宽连续 [UPGRADE_HOLD_MILLIS] 都够新级别所需的 115%；
 * - 改分辨率或帧率都要重建编码器并发关键帧，两次之间至少隔 [REBUILD_INTERVAL_MILLIS]，除非带宽已不到当前所需的一半；
 *   等待期间先只降码率；
 * - 级别不变时码率跟着估计走。
 *
 * 每条媒体连接一个实例，不是线程安全的。
 */
class QualityController {
    private var request: QualityRequest? = null
    private var current: EncoderTarget? = null
    private var upgradeSince: Long? = null
    private var lastRebuild: Long? = null

    fun update(
        request: QualityRequest,
        network: NetworkEstimate,
        nowMillis: Long,
    ): EncoderTarget {
        val wanted = request.decide(network)
        val active = current
        if (active == null || request != this.request) {
            this.request = request
            upgradeSince = null
            return adopt(wanted, active, nowMillis)
        }
        if (wanted.load < active.load) {
            upgradeSince = null
            val starved = network.availableKbps * QualityPolicy.BANDWIDTH_HEADROOM < request.required(active) * EMERGENCY_RATIO
            return if (starved || mayRebuild(active, wanted, nowMillis)) {
                adopt(wanted, active, nowMillis)
            } else {
                hold(active, request, network)
            }
        }
        // 升级按打了折扣的带宽判断：刚好够的时候不升，免得升上去又马上降回来。
        val affordable = request.decide(network.copy(availableKbps = (network.availableKbps / UPGRADE_MARGIN).toInt()))
        if (affordable.load <= active.load) {
            upgradeSince = null
            return hold(active, request, network)
        }
        val since = upgradeSince ?: nowMillis.also { upgradeSince = it }
        if (nowMillis - since < UPGRADE_HOLD_MILLIS || !mayRebuild(active, affordable, nowMillis)) return hold(active, request, network)
        upgradeSince = null
        return adopt(affordable, active, nowMillis)
    }

    private fun adopt(
        target: EncoderTarget,
        previous: EncoderTarget?,
        nowMillis: Long,
    ): EncoderTarget {
        if (previous != null && !target.sameEncoder(previous)) lastRebuild = nowMillis
        current = target
        return target
    }

    private fun hold(
        active: EncoderTarget,
        request: QualityRequest,
        network: NetworkEstimate,
    ): EncoderTarget {
        val bitrate =
            QualityPolicy.bitrateFor(
                active.width,
                active.height,
                active.fps,
                request.mode,
                request.codec,
                request.limits,
                network,
                request.path,
            )
        return active.copy(bitrateKbps = bitrate).also { current = it }
    }

    private fun mayRebuild(
        active: EncoderTarget,
        next: EncoderTarget,
        nowMillis: Long,
    ): Boolean = next.sameEncoder(active) || lastRebuild.let { it == null || nowMillis - it >= REBUILD_INTERVAL_MILLIS }

    private fun QualityRequest.decide(network: NetworkEstimate): EncoderTarget =
        QualityPolicy.decide(mode, codec, source, limits, network, path)

    private fun QualityRequest.required(target: EncoderTarget): Double =
        QualityPolicy.requiredKbps(target.width, target.height, target.fps, mode, codec, path)

    /** 只有码率不同时编码器可以直接改，不必重建。 */
    private fun EncoderTarget.sameEncoder(other: EncoderTarget): Boolean =
        width == other.width && height == other.height && fps == other.fps

    /** 级别高低按每秒像素数比较：降级阶梯上它单调递减。 */
    private val EncoderTarget.load: Long get() = width.toLong() * height * fps

    companion object {
        const val UPGRADE_HOLD_MILLIS = 3_000L
        const val REBUILD_INTERVAL_MILLIS = 5_000L
        private const val UPGRADE_MARGIN = 1.15
        private const val EMERGENCY_RATIO = 0.5
    }
}
