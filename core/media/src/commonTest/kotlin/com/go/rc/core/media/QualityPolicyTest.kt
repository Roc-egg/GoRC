package com.go.rc.core.media

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.VideoCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QualityPolicyTest {
    private val source4k = VideoSourceInfo(3840, 2160, 60)
    private val source1080 = VideoSourceInfo(1920, 1080, 60)
    private val plenty = NetworkEstimate(availableKbps = 500_000, rttMs = 2, lossRate = 0.0)

    private fun decide(
        mode: QualityMode,
        source: VideoSourceInfo = source4k,
        kbps: Int = 500_000,
        path: ConnectionPath = ConnectionPath.P2P,
        limits: QualityLimits = QualityLimits(),
        codec: VideoCodec = VideoCodec.H265,
    ) = QualityPolicy.decide(mode, codec, source, limits, NetworkEstimate(kbps, 30, 0.0), path)

    @Test
    fun originalKeepsSourceResolutionAndDropsFrameRate() {
        val target = decide(QualityMode.ORIGINAL, kbps = 8_000)
        assertEquals(3840, target.width)
        assertEquals(2160, target.height)
        assertTrue(target.fps < 60, "带宽不足时原画档应降帧率：$target")
    }

    @Test
    fun smoothCapsAt1080pAndKeeps30FpsFloor() {
        val ample = decide(QualityMode.SMOOTH)
        assertEquals(1920, ample.width)
        assertEquals(1080, ample.height)
        assertEquals(60, ample.fps)

        val starved = decide(QualityMode.SMOOTH, kbps = 400)
        assertEquals(30, starved.fps)
        assertTrue(starved.width < 1920)
    }

    @Test
    fun autoUsesSourceResolutionOnLanAnd1440pOnWan() {
        val lan = decide(QualityMode.AUTO, path = ConnectionPath.LAN_DIRECT)
        assertEquals(3840, lan.width)
        val wan = decide(QualityMode.AUTO, path = ConnectionPath.RELAY)
        assertEquals(2560, wan.width)
        assertEquals(1440, wan.height)
    }

    @Test
    fun frameRateRespectsUserAndViewerLimits() {
        val high = VideoSourceInfo(2560, 1440, 144)
        assertEquals(60, decide(QualityMode.AUTO, high, path = ConnectionPath.LAN_DIRECT).fps)
        assertEquals(
            120,
            decide(
                QualityMode.AUTO,
                high,
                path = ConnectionPath.LAN_DIRECT,
                limits = QualityLimits(maxFps = FrameRateLimit.FOLLOW_DISPLAY, viewerRefreshRate = 120),
            ).fps,
        )
    }

    @Test
    fun bitrateRespectsCapsAndFloor() {
        val capped = decide(QualityMode.ORIGINAL, limits = QualityLimits(maxBitrateKbps = 12_000))
        assertTrue(capped.bitrateKbps <= 12_000)
        val presetCap = decide(QualityMode.SMOOTH, source1080)
        assertTrue(presetCap.bitrateKbps <= 20_000)
        val floor = decide(QualityMode.SMOOTH, kbps = 10)
        assertEquals(QualityPolicy.MIN_BITRATE_KBPS, floor.bitrateKbps)
    }

    @Test
    fun dimensionsAreEvenAndKeepAspectRatio() {
        val odd = VideoSourceInfo(2559, 1599, 60)
        val target = decide(QualityMode.SMOOTH, odd, kbps = 3_000)
        assertEquals(0, target.width % 2)
        assertEquals(0, target.height % 2)
        val ratio = target.width.toDouble() / target.height
        assertTrue(kotlin.math.abs(ratio - 2559.0 / 1599) < 0.01, "宽高比偏差过大：$target")
    }

    @Test
    fun h264NeedsMoreBitrateThanH265ForSameStep() {
        val h265 = decide(QualityMode.AUTO, source1080, kbps = 50_000, codec = VideoCodec.H265)
        val h264 = decide(QualityMode.AUTO, source1080, kbps = 50_000, codec = VideoCodec.H264)
        assertEquals(h265.width, h264.width)
        assertTrue(h264.bitrateKbps > h265.bitrateKbps)
    }

    @Test
    fun plentyOfBandwidthOnLanIsNeverWasted() {
        val target =
            QualityPolicy.decide(
                QualityMode.SMOOTH,
                VideoCodec.H265,
                source1080,
                QualityLimits(),
                plenty,
                ConnectionPath.LAN_DIRECT,
            )
        // 1080p60 H.265 约需 6.2 Mbps，流畅档饱和倍数为 2。
        assertTrue(target.bitrateKbps in 12_000..12_500, "$target")
    }

    @Test
    fun documentedExampleTableMatches() {
        // docs/04-media-and-latency.md §3.4：被控端 1920×1080@60，H.265，公网 P2P；改参数时两边同步修改。
        val expectations =
            listOf(
                Triple(QualityMode.AUTO, 50_000, EncoderTarget(1920, 1080, 60, 18_662)),
                Triple(QualityMode.SMOOTH, 50_000, EncoderTarget(1920, 1080, 60, 12_442)),
                Triple(QualityMode.ORIGINAL, 50_000, EncoderTarget(1920, 1080, 60, 37_325)),
                Triple(QualityMode.AUTO, 8_000, EncoderTarget(1920, 1080, 60, 7_200)),
                Triple(QualityMode.ORIGINAL, 8_000, EncoderTarget(1920, 1080, 45, 7_200)),
                Triple(QualityMode.AUTO, 4_000, EncoderTarget(1440, 810, 60, 3_600)),
                Triple(QualityMode.SMOOTH, 4_000, EncoderTarget(1440, 810, 60, 3_600)),
                Triple(QualityMode.ORIGINAL, 4_000, EncoderTarget(1920, 1080, 20, 3_600)),
                Triple(QualityMode.AUTO, 1_500, EncoderTarget(960, 540, 30, 1_350)),
                Triple(QualityMode.SMOOTH, 1_500, EncoderTarget(720, 404, 60, 1_350)),
                Triple(QualityMode.ORIGINAL, 1_500, EncoderTarget(1920, 1080, 10, 1_350)),
            )
        for ((mode, kbps, expected) in expectations) {
            assertEquals(expected, decide(mode, source1080, kbps = kbps), "$mode @ $kbps kbps")
        }
    }

    /** docs/04 §3.6 的示例：带宽估计接入前，按假定网络算出的三档目标（被控端为 2880×1800 的 Retina 屏，H.264）。 */
    @Test
    fun assumedNetworkTargetsMatchDocumentedExamples() {
        val retina = VideoSourceInfo(2880, 1800, 60)

        fun assumed(
            mode: QualityMode,
            path: ConnectionPath,
            source: VideoSourceInfo = retina,
        ) = QualityPolicy.decide(mode, VideoCodec.H264, source, QualityLimits(), AssumedNetwork.estimate(path), path)

        assertEquals(EncoderTarget(2880, 1800, 60, 27_000), assumed(QualityMode.AUTO, ConnectionPath.LAN_DIRECT))
        assertEquals(EncoderTarget(1920, 1200, 60, 20_000), assumed(QualityMode.SMOOTH, ConnectionPath.LAN_DIRECT))
        assertEquals(EncoderTarget(2880, 1800, 30, 27_000), assumed(QualityMode.ORIGINAL, ConnectionPath.LAN_DIRECT))
        assertEquals(EncoderTarget(1440, 810, 30, 5_400), assumed(QualityMode.AUTO, ConnectionPath.P2P, source1080))
    }
}
