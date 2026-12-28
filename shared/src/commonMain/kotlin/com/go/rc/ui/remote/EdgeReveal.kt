package com.go.rc.ui.remote

import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs

/**
 * 全屏时工具栏什么时候出来（docs/01 §8.2，桌面）：鼠标在屏幕最上边、工具栏那一段停一小会儿就出来，离开工具栏一小会儿后收回。
 *
 * 要停一小会儿，也不是整条上边都算：对方的菜单栏、窗口的关闭按钮多半也在画面最上边，点它们时鼠标常常会冲到边上，
 * 不能一碰就把它们挡住。
 */
internal class EdgeReveal(
    /** 工具栏的高度（dp）；鼠标还在上面时不收。 */
    private val barHeight: Int,
    now: Long,
) {
    /** 刚进全屏时先显示一会儿，让用户知道它在哪里、怎么退出。 */
    var visible = true
        private set
    private var since = now + INTRO_MILLIS - LEAVE_MILLIS

    /**
     * [pointer] 为鼠标相对屏幕上边正中的位置，不在这块屏幕上时为 null；[barWidth] 为工具栏的宽度；[now] 为毫秒。
     * 返回工具栏该不该显示。
     */
    fun update(
        pointer: IntOffset?,
        barWidth: Int,
        now: Long,
    ): Boolean {
        fun within(
            slack: Int,
            depth: Int,
        ) = pointer != null && abs(pointer.x) <= barWidth / 2 + slack && pointer.y <= depth
        val holding = if (visible) within(SLACK, barHeight + SLACK) else !within(0, EDGE)
        if (holding) {
            since = maxOf(since, now)
        } else if (now - since >= if (visible) LEAVE_MILLIS else DWELL_MILLIS) {
            visible = !visible
            since = now
        }
        return visible
    }

    private companion object {
        const val EDGE = 1
        const val SLACK = 12
        const val DWELL_MILLIS = 350L
        const val LEAVE_MILLIS = 700L
        const val INTRO_MILLIS = 3_000L
    }
}
