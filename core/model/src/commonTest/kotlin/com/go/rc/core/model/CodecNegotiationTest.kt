package com.go.rc.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CodecNegotiationTest {
    private val hw265 = CodecSupport(VideoCodec.H265, hardware = true)
    private val sw265 = CodecSupport(VideoCodec.H265, hardware = false)
    private val hw264 = CodecSupport(VideoCodec.H264, hardware = true)
    private val sw264 = CodecSupport(VideoCodec.H264, hardware = false)

    @Test
    fun autoPrefersHardwareH265OnBothEnds() {
        assertEquals(
            VideoCodec.H265,
            CodecNegotiation.select(CodecPreference.AUTO, setOf(hw265, hw264), setOf(hw265, hw264)),
        )
    }

    @Test
    fun autoAvoidsSoftwareH265() {
        // 主控端只能软件解 HEVC 时，自动模式退回双端硬件 H.264。
        assertEquals(
            VideoCodec.H264,
            CodecNegotiation.select(CodecPreference.AUTO, setOf(hw265, hw264), setOf(sw265, hw264)),
        )
    }

    @Test
    fun autoFallsBackToSoftwareH264BeforeSoftwareH265() {
        assertEquals(
            VideoCodec.H264,
            CodecNegotiation.select(CodecPreference.AUTO, setOf(sw265, sw264), setOf(sw265, sw264)),
        )
    }

    @Test
    fun forcedH265AcceptsSoftwareImplementation() {
        assertEquals(
            VideoCodec.H265,
            CodecNegotiation.select(CodecPreference.H265, setOf(hw265, hw264), setOf(sw265, hw264)),
        )
    }

    @Test
    fun forcedCodecFallsBackWhenUnsupported() {
        assertEquals(
            VideoCodec.H264,
            CodecNegotiation.select(CodecPreference.H265, setOf(hw264), setOf(hw265, hw264)),
        )
        assertEquals(
            VideoCodec.H265,
            CodecNegotiation.select(CodecPreference.H264, setOf(hw265), setOf(hw265)),
        )
    }

    @Test
    fun noCommonCodecReturnsNull() {
        assertNull(CodecNegotiation.select(CodecPreference.AUTO, setOf(hw265), setOf(hw264)))
    }
}
