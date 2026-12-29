package com.go.rc.ui.remote

import com.go.rc.core.protocol.ControlMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionStatsTest {
    /** 只有排除了编码跟不上与丢在路上，才能说是画面没怎么变。 */
    @Test
    fun lowFrameRateIsOnlyCalledStillWhenNothingElseExplainsIt() {
        val still = ControlMessage.StreamStats(encodedFps = 5, encodeMicros = 4_000)
        assertTrue(isMostlyStill(still, decodedFps = 5, targetFps = 60))
        assertFalse(isMostlyStill(still.copy(encodeMicros = 40_000), decodedFps = 5, targetFps = 60), "编码一帧要 40 ms：是编码跟不上")
        assertFalse(isMostlyStill(still.copy(encodedFps = 30), decodedFps = 8, targetFps = 60), "发了 30 帧只解出 8 帧：丢在路上或解码跟不上")
        assertFalse(isMostlyStill(still.copy(encodedFps = 58), decodedFps = 57, targetFps = 60))
        assertFalse(isMostlyStill(still.copy(encodeMicros = null), decodedFps = 5, targetFps = 60), "不知道编码耗时就不下结论")
        assertFalse(isMostlyStill(null, decodedFps = 5, targetFps = 60), "对方是旧版本")
        assertFalse(isMostlyStill(still, decodedFps = 5, targetFps = null))
    }

    @Test
    fun formatsBitrateWithOneDecimal() {
        assertEquals(listOf("0.0", "0.9", "1.2", "60.0"), listOf(40, 999, 1_250, 60_000).map(::formatMbps))
    }
}
