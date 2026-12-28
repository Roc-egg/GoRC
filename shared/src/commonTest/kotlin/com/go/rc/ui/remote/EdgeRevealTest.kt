package com.go.rc.ui.remote

import androidx.compose.ui.unit.IntOffset
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 桌面全屏时工具栏的出现与收回。 */
class EdgeRevealTest {
    private var now = 0L
    private val reveal = EdgeReveal(barHeight = 56, now = now)

    /** 鼠标离上边 [fromTop]、离正中 [fromCenter]，停留 [millis] 毫秒之后，工具栏在不在。 */
    private fun stay(
        fromTop: Int?,
        millis: Long,
        fromCenter: Int = 0,
    ): Boolean {
        val end = now + millis
        while (now < end) {
            now += 50
            reveal.update(fromTop?.let { IntOffset(fromCenter, it) }, barWidth = 600, now)
        }
        return reveal.visible
    }

    @Test
    fun showsItselfFirstThenGetsOutOfTheWay() {
        assertTrue(stay(400, 2_000), "刚进全屏先让人看到")
        assertFalse(stay(400, 2_000))
    }

    @Test
    fun comesBackOnlyWhenThePointerRestsOnTheEdge() {
        stay(400, 5_000)
        assertFalse(stay(0, 200), "点对方的菜单栏时碰一下不算")
        assertFalse(stay(10, 2_000), "对方的菜单栏上")
        assertTrue(stay(0, 500))
        assertTrue(stay(40, 5_000), "鼠标在工具栏上时不收")
        assertTrue(stay(300, 500))
        assertFalse(stay(300, 500))
    }

    @Test
    fun leavesTheCornersToTheOtherSide() {
        stay(400, 5_000)
        assertFalse(stay(0, 2_000, fromCenter = -700), "左上角是对方的菜单")
        assertFalse(stay(0, 2_000, fromCenter = 700), "右上角是对方窗口的关闭按钮")
        assertTrue(stay(0, 500, fromCenter = 280))
        assertFalse(stay(20, 2_000, fromCenter = 500), "从侧面离开也收回")
    }

    @Test
    fun hidesWhenThePointerLeavesTheScreen() {
        assertFalse(stay(null, 5_000))
        assertFalse(stay(null, 5_000), "鼠标在另一块屏幕上，不出来")
    }
}
