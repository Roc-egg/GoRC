package com.go.rc.controlled

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 远端鼠标 → 单指触摸（docs/02 §3.1）：一次只有一段在执行，段段首尾相接，结束时手指一定抬起。 */
class TouchGesturesTest {
    private val segments = mutableListOf<GestureSegment>()
    private var accept = true
    private val gestures =
        TouchGestures {
            if (accept) segments += it
            accept
        }.apply { setBounds(1000, 2000) }

    /** 反复确认“上一段执行完了”，直到不再有新的段。 */
    private fun finishAll() {
        var last = -1
        while (segments.size != last) {
            last = segments.size
            gestures.onSegmentCompleted()
        }
    }

    private fun assertContinuous() {
        segments.zipWithNext { a, b ->
            assertEquals(a.continues, !b.starts, "手指没抬起就必须接着走，抬起后必须重新按下")
            if (a.continues) assertEquals(a.toX to a.toY, b.fromX to b.fromY, "下一段必须从上一段的终点开始")
        }
    }

    @Test
    fun clickPressesAndLifts() {
        gestures.press(100f, 200f)
        gestures.release(100f, 200f)
        assertEquals(1, segments.size, "上一段没执行完不能派发下一段")
        finishAll()
        assertEquals(listOf(true to true, false to false), segments.map { it.starts to it.continues })
        assertContinuous()
    }

    @Test
    fun dragOnlyKeepsTheLatestPosition() {
        gestures.press(100f, 100f)
        repeat(50) { gestures.move(100f + it, 100f) }
        gestures.release(300f, 100f)
        finishAll()
        assertEquals(3, segments.size, "积压的移动合并为一段")
        assertEquals(149f, segments[1].toX)
        assertEquals(300f, segments[2].toX)
        assertFalse(segments.last().continues)
        assertContinuous()
    }

    @Test
    fun hoverDoesNotTouch() {
        gestures.move(10f, 10f)
        gestures.release(10f, 10f)
        assertTrue(segments.isEmpty())
    }

    @Test
    fun touchingTheScreenCancelsTheDragUntilTheNextPress() {
        gestures.press(100f, 100f)
        gestures.onSegmentCancelled()
        gestures.move(200f, 200f)
        gestures.release(200f, 200f)
        assertEquals(1, segments.size, "被本机用户打断后忽略剩余的拖动")
        gestures.press(300f, 300f)
        gestures.release(300f, 300f)
        finishAll()
        assertEquals(3, segments.size)
        assertTrue(segments[1].starts)
        assertFalse(segments.last().continues)
    }

    @Test
    fun wheelSlidesThenRestsBeforeLifting() {
        gestures.scroll(500f, 1000f, 0f, -100f)
        gestures.scroll(500f, 1000f, 0f, -100f)
        gestures.scroll(500f, 1000f, 0f, -100f)
        finishAll()
        assertEquals(1000f to 900f, segments[0].fromY to segments[0].toY)
        assertEquals(700f, segments[1].toY, "执行期间到达的滚动合并")
        val rest = segments[2]
        assertEquals(rest.fromY, rest.toY)
        assertTrue(rest.continues && rest.durationMillis >= 100, "先停住再抬起，不触发惯性")
        assertFalse(segments.last().continues)
        assertContinuous()
    }

    @Test
    fun longScrollRestartsFromThePointerInsteadOfStopping() {
        gestures.scroll(500f, 1000f, 0f, -2500f)
        finishAll()
        val moved = segments.filter { it.fromY != it.toY }.sumOf { (it.fromY - it.toY).toDouble() }
        assertEquals(2500.0, moved, 2.0)
        assertTrue(segments.count { it.starts } >= 2, "到边缘后抬起，回到起点接着滚")
        assertTrue(segments.all { it.toY in 0f..2000f })
        assertContinuous()
    }

    @Test
    fun scrollAtTheEdgeDoesNotLoopForever() {
        gestures.scroll(500f, 0f, 0f, -500f)
        finishAll()
        assertTrue(segments.isEmpty())
    }

    @Test
    fun clickAfterWheelLiftsTheScrollingFingerFirst() {
        gestures.scroll(500f, 1000f, 0f, 100f)
        gestures.press(100f, 100f)
        gestures.release(100f, 100f)
        finishAll()
        assertEquals(2, segments.count { it.starts })
        assertEquals(2, segments.count { !it.continues })
        assertContinuous()
    }

    @Test
    fun endingTheSessionLiftsTheFinger() {
        gestures.press(100f, 100f)
        gestures.move(200f, 200f)
        gestures.liftAll()
        finishAll()
        assertFalse(segments.last().continues)
        assertEquals(100f, segments.last().toX, "排队中的移动不再执行")
        val count = segments.size
        gestures.liftAll()
        finishAll()
        assertEquals(count, segments.size)
    }

    @Test
    fun rejectedGestureDoesNotBlockLaterOnes() {
        accept = false
        gestures.press(100f, 100f)
        gestures.move(150f, 150f)
        gestures.release(150f, 150f)
        accept = true
        gestures.press(200f, 200f)
        gestures.release(200f, 200f)
        finishAll()
        assertEquals(2, segments.size)
        assertContinuous()
    }
}
