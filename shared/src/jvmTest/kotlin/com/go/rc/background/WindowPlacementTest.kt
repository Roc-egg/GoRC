package com.go.rc.background

import java.awt.Point
import java.awt.Rectangle
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowPlacementTest {
    private val screen = Rectangle(0, 0, 1920, 1080)

    /** 整个屏幕的正中，菜单栏、程序坞、任务栏占的地方不扣掉。 */
    @Test
    fun windowsOpenInTheMiddleOfTheWholeScreen() {
        assertEquals(Rectangle(400, 180, 1120, 720), centered(screen, 1120, 720))
        // 主屏幕左边的副屏：坐标是负的。
        assertEquals(Rectangle(-2160, 360, 1120, 720), centered(Rectangle(-2880, 0, 2560, 1440), 1120, 720))
    }

    @Test
    fun windowsNeverExceedTheScreen() {
        assertEquals(Rectangle(80, 0, 1120, 700), centered(Rectangle(0, 0, 1280, 700), 1120, 720))
    }

    /** 从标签移出来的控制窗口与原来的一样大，正好盖住就看不出有两个。 */
    @Test
    fun windowsOfTheSameSizeDoNotHideEachOther() {
        val first = centered(screen, 1180, 780)
        val second = centered(screen, 1180, 780, setOf(first.location))
        assertEquals(Point(first.x + 28, first.y + 28), second.location)
        assertEquals(Point(first.x + 56, first.y + 56), centered(screen, 1180, 780, setOf(first.location, second.location)).location)
        // 大小不一样的各在各的正中。
        assertEquals(Point(440, 190), centered(screen, 1040, 700, setOf(first.location)).location)
    }
}
