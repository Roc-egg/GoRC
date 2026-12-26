package com.go.rc.background

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 关闭窗口后留在后台（ADR-038）。 */
class DesktopBackgroundTest {
    private val directory: File = Files.createTempDirectory("gorc-background").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun closingHidesTheWindowAndExplainsOnlyOnce() {
        var explained = 0

        fun launch() = DesktopBackground(startHidden = false, explain = { explained++ }, explained = File(directory, "explained"))

        val background = launch()
        assertTrue(background.windowShown.value)
        repeat(2) {
            assertTrue(background.closeWindow(), "不退出")
            assertFalse(background.windowShown.value)
            background.bringToFront()
            assertTrue(background.windowShown.value)
        }
        assertTrue(launch().closeWindow())
        assertEquals(1, explained, "说过一次，以后（包括重新启动后）不再说")
    }

    @Test
    fun closingQuitsWhenTheSettingIsOff() {
        val background = DesktopBackground(startHidden = false, explain = null, explained = null)
        background.setKeepRunning(false)
        assertFalse(background.closeWindow(), "应当退出")
        assertTrue(background.windowShown.value)
    }

    @Test
    fun startsHiddenAfterLogin() {
        assertFalse(DesktopBackground(startHidden = true, explain = null, explained = null).windowShown.value)
    }

    @Test
    fun openingAgainWakesTheRunningOne() {
        val shown = CountDownLatch(1)
        val running = assertNotNull(SingleInstance.acquire(directory, wake = true))
        running.onRequest(shown::countDown)
        assertNull(SingleInstance.acquire(directory, wake = false), "登录后自动启动的不打扰")
        assertFalse(shown.await(1_200, TimeUnit.MILLISECONDS))
        assertNull(SingleInstance.acquire(directory, wake = true), "已经在运行")
        assertTrue(shown.await(3, TimeUnit.SECONDS), "叫它把窗口显示出来")

        running.release()
        assertNotNull(SingleInstance.acquire(directory, wake = true), "退出后可以再打开").release()
    }
}
