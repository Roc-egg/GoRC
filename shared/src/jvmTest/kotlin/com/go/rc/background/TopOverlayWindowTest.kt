package com.go.rc.background

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Rectangle
import java.awt.event.ComponentEvent
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.fail
import java.awt.Window as AwtWindow

/**
 * 悬浮工具栏每次打开都要在窗口上边正中、大小正好。系统报来的大小晚到时，曾经把它盖成屏幕中间的一个点。
 * 正常情况下很难碰上，所以打开期间不停地补发系统的通知。
 * 要有桌面，只在 CI 上跑；窗口是透明的，在本机跑（-Pgorc.engine.tests=required）时也看不见。
 */
class TopOverlayWindowTest {
    private var window: ComposeWindow? = null
    private var open by mutableStateOf(true)
    private var shown by mutableStateOf(false)

    private fun main() =
        application(exitProcessOnExit = false) {
            if (!open) return@application
            val state = rememberWindowState(position = WindowPosition(100.dp, 200.dp), size = DpSize(800.dp, 500.dp))
            Window(onCloseRequest = {}, state = state, undecorated = true, focusable = false) {
                SideEffect {
                    window.opacity = 0f
                    this@TopOverlayWindowTest.window = window
                }
                if (shown) TopOverlayWindow(window, visible = true) { Box(Modifier.size(300.dp, 40.dp)) }
            }
        }

    @Test
    fun opensAtTheTopCenterEveryTime() {
        if (System.getProperty("gorc.engine.required") != "true") return println("跳过：要打开窗口，只在 CI 上跑")
        val app = thread { main() }
        try {
            waitUntil("主窗口出现") { window?.isShowing == true }
            val owner = onUi { window!!.bounds }
            val expected = Rectangle(owner.x + (owner.width - 300) / 2, owner.y, 300, 40)
            repeat(TIMES) {
                onUi { shown = true }
                waitUntil("第 ${it + 1} 次打开后在 $expected") {
                    onUi { overlayWindow()?.let(::repeatSystemEvents) }
                    overlay() == expected
                }
                onUi { shown = false }
                waitUntil("关掉") { overlay() == null }
            }
        } finally {
            onUi { open = false }
            app.join(10_000)
        }
    }

    private fun overlayWindow(): AwtWindow? = window!!.ownedWindows.firstOrNull { it.isDisplayable }

    private fun overlay(): Rectangle? = onUi { overlayWindow()?.bounds }

    private fun repeatSystemEvents(overlay: AwtWindow) {
        overlay.dispatchEvent(ComponentEvent(overlay, ComponentEvent.COMPONENT_RESIZED))
        overlay.dispatchEvent(ComponentEvent(overlay, ComponentEvent.COMPONENT_MOVED))
    }

    private fun waitUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("等不到：$what。现在 ${window?.let { overlay() }}")
            Thread.sleep(1)
        }
    }

    private fun <T> onUi(block: () -> T): T = FutureTask(block).also(SwingUtilities::invokeLater).get()

    private companion object {
        const val TIMES = 12

        /** CI 的机器慢，第一个窗口要好几秒才出来。 */
        const val TIMEOUT_NANOS = 30_000_000_000L
    }
}
