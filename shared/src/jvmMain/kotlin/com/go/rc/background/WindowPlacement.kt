package com.go.rc.background

import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.GraphicsConfiguration
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle

/**
 * 打开时在整个屏幕正中的窗口（docs/01 §8.6）。[screen] 为 null 时用主屏幕；[taken] 为已经开着的窗口的左上角，正好重合时
 * 往右下错开一点，否则看不出有几个。
 *
 * 不用 Compose 的 `WindowPosition(Alignment.Center)`：它读窗口当时的大小来算，而刚建好的窗口大小还没定下来，读到的可能是
 * 最小尺寸，窗口就偏到右下；它还会先扣掉菜单栏、程序坞与任务栏，算出来的不是屏幕正中。
 */
fun centeredWindowState(
    width: Int,
    height: Int,
    screen: GraphicsConfiguration? = null,
    taken: Set<Point> = emptySet(),
): WindowState {
    val device = screen ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    val bounds = centered(device.bounds, width, height, taken)
    return WindowState(position = WindowPosition(bounds.x.dp, bounds.y.dp), width = bounds.width.dp, height = bounds.height.dp)
}

/** 屏幕比窗口还小时缩到屏幕大小。 */
internal fun centered(
    screen: Rectangle,
    width: Int,
    height: Int,
    taken: Set<Point> = emptySet(),
): Rectangle {
    val size = Dimension(minOf(width, screen.width), minOf(height, screen.height))
    val at = Point(screen.x + (screen.width - size.width) / 2, screen.y + (screen.height - size.height) / 2)
    while (at in taken) at.translate(CASCADE, CASCADE)
    return Rectangle(at, size)
}

/** 等窗口有了自己的大小再限制：建窗口的过程中就设，窗口会先变成这个最小尺寸，之后定下来的大小与位置可能被它盖掉。 */
fun ComposeWindow.limitSize(
    width: Int,
    height: Int,
) = EventQueue.invokeLater { minimumSize = Dimension(width, height) }

private const val CASCADE = 28
