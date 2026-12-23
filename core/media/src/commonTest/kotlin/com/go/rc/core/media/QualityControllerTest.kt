package com.go.rc.core.media

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.VideoCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 画质控制器的防抖规则（docs/04 §3.5）。 */
class QualityControllerTest {
    private val request =
        QualityRequest(
            mode = QualityMode.AUTO,
            codec = VideoCodec.H264,
            source = VideoSourceInfo(1920, 1080, 60),
            limits = QualityLimits(),
            path = ConnectionPath.P2P,
        )
    private val controller = QualityController()
    private var now = 0L

    /** 每 200 ms 更新一次，持续 [seconds] 秒，返回最后的目标。 */
    private fun run(
        kbps: Int,
        seconds: Double,
        request: QualityRequest = this.request,
    ): EncoderTarget {
        lateinit var target: EncoderTarget
        repeat((seconds * 5).toInt()) {
            target = controller.update(request, NetworkEstimate(kbps, 30, 0.0), now)
            now += 200
        }
        return target
    }

    @Test
    fun downgradesImmediately() {
        assertEquals(1920, run(20_000, 1.0).width)
        val reduced = run(4_000, 0.2)
        assertTrue(reduced.width < 1920 && reduced.bitrateKbps <= 3_600, "带宽骤降应立即降级：$reduced")
    }

    @Test
    fun upgradesOnlyAfterSustainedHeadroom() {
        run(4_000, 1.0)
        val low = run(4_000, 6.0)
        assertEquals(low.width, run(20_000, 2.8).width, "富余不到 3 秒不升")
        run(4_000, 0.2) // 中断一次，重新计时
        assertEquals(low.width, run(20_000, 2.8).width)
        assertEquals(1920, run(20_000, 0.6).width, "持续 3 秒后升级")
    }

    @Test
    fun barelyEnoughBandwidthDoesNotOscillate() {
        // 1080p60 H.264 需要约 9.95 Mbps，留一成余量后约 11.06 Mbps：在它附近波动时不应来回切换。
        run(20_000, 1.0)
        run(9_000, 6.0)
        val sizes = mutableSetOf<Int>()
        repeat(100) { i -> sizes += run(if (i % 2 == 0) 11_200 else 11_900, 0.2).width }
        assertEquals(1, sizes.size, "在临界带宽附近不应来回改分辨率：$sizes")
    }

    @Test
    fun resizesAtMostEveryFiveSecondsUnlessStarved() {
        run(20_000, 6.0)
        val first = run(8_000, 0.2)
        assertTrue(first.width < 1920)
        // 刚改过分辨率，带宽又略降：先只降码率。
        val second = run(5_000, 0.2)
        assertEquals(first.width, second.width)
        assertTrue(second.bitrateKbps < first.bitrateKbps)
        // 降到不足当前所需的一半：不等了。
        assertTrue(run(1_500, 0.2).width < first.width, "带宽严重不足时立即再降")
    }

    @Test
    fun frameRateChangesAreLimitedLikeResizes() {
        // 原画只降帧率；改帧率同样要重建编码器。真机上带宽来回波动时曾经 28 分钟重建 78 次（2026-12-23）。
        val original = request.copy(mode = QualityMode.ORIGINAL)
        run(30_000, 6.0, original)
        val changes = mutableListOf<Int>()
        repeat(150) { i -> changes += run(if (i / 5 % 2 == 0) 9_000 else 30_000, 0.2, original).fps }
        val rebuilds = changes.zipWithNext().count { (a, b) -> a != b }
        assertTrue(rebuilds <= 6, "30 秒内最多每 5 秒改一次帧率，实际 $rebuilds 次")
    }

    @Test
    fun bitrateFollowsTheEstimateWithinALevel() {
        val before = run(20_000, 1.0)
        val after = run(16_000, 0.2)
        assertEquals(before.width to before.fps, after.width to after.fps)
        assertEquals(14_400, after.bitrateKbps)
    }

    @Test
    fun changingTheModeTakesEffectAtOnce() {
        run(4_000, 1.0)
        val original = run(4_000, 0.2, request.copy(mode = QualityMode.ORIGINAL))
        assertEquals(1920, original.width, "用户切到原画立即恢复原始分辨率")
        assertTrue(original.fps < 60)
    }
}
