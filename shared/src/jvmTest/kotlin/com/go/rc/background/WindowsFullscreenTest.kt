package com.go.rc.background

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Canvas
import java.awt.Frame
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import java.awt.Robot
import java.io.File
import java.util.concurrent.FutureTask
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Windows 上真的开一个窗口进出全屏，结构与会话页相同：上面是工具栏，下面是重量级画布，全屏时工具栏换成悬浮的小窗口（docs/01 §8.2）。
 * 每一步的屏幕截图放在 `build/fullscreen/`。其他系统上跳过：会占住用户的屏幕。
 */
class WindowsFullscreenTest {
    private val fullscreen = DesktopFullscreen()
    private val canvas = Canvas().apply { background = java.awt.Color.RED }
    private var window: ComposeWindow? = null
    private var open by mutableStateOf(true)

    private fun main() =
        application(exitProcessOnExit = false) {
            if (!open) return@application
            val state = rememberWindowState(position = WindowPosition(90.dp, 70.dp), size = DpSize(760.dp, 520.dp))
            LaunchedEffect(state) { snapshotFlow { state.placement }.collect(fullscreen::onPlacementChanged) }
            Window(onCloseRequest = {}, state = state, title = "全屏测试") {
                SideEffect {
                    this@WindowsFullscreenTest.window = window
                    fullscreen.attach(state, window)
                }
                val active by fullscreen.active.collectAsState()
                Column(Modifier.fillMaxSize().background(Color.Blue)) {
                    if (!active) Box(Modifier.fillMaxWidth().height(BAR_HEIGHT.dp).background(Color.Green))
                    SwingPanel(factory = remember { { canvas } }, modifier = Modifier.fillMaxSize())
                }
                if (active) fullscreen.TopOverlay(visible = true) { Box(Modifier.size(300.dp, 40.dp).background(Color.Yellow)) }
            }
        }

    @Test
    fun fillsTheScreenAndComesBackExactly() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        if (System.getProperty("gorc.engine.required") != "true") return println("跳过：会占住屏幕，只在 CI 上跑")
        val app = thread { main() }
        try {
            await("窗口出现") { canvas.isShowing && canvas.height > 0 && window?.isActive == true }
            Thread.sleep(SETTLE_MILLIS)
            val before = look()
            println("进入前 $before")
            assertTrue(before.insets.top > 0, "一开始有标题栏")

            onUi { fullscreen.enter(portrait = false) }
            assertFullscreen("1-全屏")

            // 失去焦点时不能退出，也不能最小化：用户会切到别的窗口再切回来。
            val other = onUi { JFrame("别的窗口").apply { setBounds(200, 200, 300, 200) }.also { it.isVisible = true } }
            await("别的窗口取得焦点") { other.isActive }
            assertEquals(Frame.NORMAL, onUi { window!!.extendedState }, "没有最小化")
            assertEquals(Color.Red, colorAt(3, 3), "还铺满屏幕")
            screenshot("2-切到别的窗口")
            onUi { other.dispose() }
            assertFullscreen("3-切回来")

            onUi { fullscreen.exit() }
            assertBackTo(before, "4-退出")

            onUi { window!!.extendedState = Frame.MAXIMIZED_BOTH }
            await("最大化") { window!!.width >= screen().width }
            Thread.sleep(SETTLE_MILLIS)
            val maximized = look()
            onUi { fullscreen.enter(portrait = false) }
            assertFullscreen("5-从最大化进入")
            onUi { fullscreen.exit() }
            assertBackTo(maximized, "6-回到最大化")
            assertEquals(Frame.MAXIMIZED_BOTH, onUi { window!!.extendedState })
            onUi { window!!.extendedState = Frame.NORMAL }
            assertBackTo(before, "7-还原")
        } finally {
            onUi { open = false }
            app.join(10_000)
        }
    }

    /** 窗口与画布的位置、大小，边框的宽度。 */
    private data class Look(
        val window: Rectangle,
        val insets: Insets,
        val canvas: Rectangle,
    )

    private fun look() =
        onUi {
            val window = window!!
            Look(window.bounds, window.insets, Rectangle(canvas.locationOnScreen, canvas.size))
        }

    private fun screen(): Rectangle = window!!.graphicsConfiguration.bounds

    private fun assertFullscreen(step: String) {
        val screen = onUi { screen() }
        waitFor(step, "窗口、画面都和屏幕一样大，没有边框") { look() == Look(screen, Insets(0, 0, 0, 0), screen) }
        assertTrue(onUi { fullscreen.active.value })
        waitFor(step, "上边正中是工具栏") { colorAt(screen.width / 2, 20) == Color.Yellow }
        // 左上角原来是标题栏，最下边原来是任务栏。
        for (at in listOf(
            Point(3, 3),
            Point(screen.width - 4, 3),
            Point(3, screen.height - 4),
            Point(screen.width / 2, screen.height - 4),
        )) {
            waitFor(step, "$at 处是画面") { colorAt(at.x, at.y) == Color.Red }
        }
        screenshot(step)
    }

    private fun assertBackTo(
        expected: Look,
        step: String,
    ) {
        waitFor(step, "回到 $expected") { look() == expected }
        assertTrue(!onUi { fullscreen.active.value })
        val content = expected.canvas
        waitFor(step, "工具栏与画面在原处") {
            colorAt(content.x + 5, content.y - BAR_HEIGHT / 2) == Color.Green &&
                colorAt(content.x + 5, content.y + 5) == Color.Red &&
                colorAt(content.x + content.width - 6, content.y + content.height - 6) == Color.Red
        }
        screenshot(step)
    }

    private val robot by lazy { Robot() }

    private fun colorAt(
        x: Int,
        y: Int,
    ): Color? {
        val pixel = robot.getPixelColor(x, y)
        return listOf(Color.Red, Color.Green, Color.Blue, Color.Yellow).firstOrNull {
            abs(it.red * 255 - pixel.red) < 40 && abs(it.green * 255 - pixel.green) < 40 && abs(it.blue * 255 - pixel.blue) < 40
        }
    }

    private fun screenshot(step: String) {
        val file = File("build/fullscreen/$step.png").apply { parentFile.mkdirs() }
        ImageIO.write(robot.createScreenCapture(onUi { screen() }), "png", file)
    }

    private fun waitFor(
        step: String,
        what: String,
        condition: () -> Boolean,
    ) {
        if (poll(condition)) return
        screenshot("$step-失败")
        fail("$step：$what。实际 ${look()}，屏幕 ${onUi { screen() }}")
    }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) = assertTrue(poll { onUi(condition) }, "等不到：$what")

    private fun poll(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun <T> onUi(block: () -> T): T = FutureTask(block).also(SwingUtilities::invokeLater).get()

    private companion object {
        const val BAR_HEIGHT = 56
        const val SETTLE_MILLIS = 1_000L
        const val TIMEOUT_NANOS = 15_000_000_000L
    }
}
