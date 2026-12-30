package com.go.rc.controlled

import androidx.compose.ui.graphics.ImageBitmap
import com.go.rc.AppSettings
import com.go.rc.PrivacyBackground
import com.go.rc.PrivacyGuard
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.rtc.DisplayDescriptor
import com.go.rc.core.rtc.PrivacyCover
import com.go.rc.core.rtc.PrivacyScreen
import com.go.rc.core.rtc.SessionLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** 隐私屏什么时候盖、什么时候撤，以及谁说了算（ADR-034）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyGuardTest {
    private val events = mutableListOf<String>()
    private var displays = listOf(display(1))
    private var works = true

    private val screen =
        object : PrivacyScreen {
            override fun show(covers: List<PrivacyCover>): Boolean {
                events += "show ${covers.map { it.displayId }}"
                return works
            }

            override fun hide() = events.add("hide")
        }

    private val lock = SessionLock { events.add("lock") }

    private val host =
        object : PrivacyHost {
            override val image: StateFlow<ImageBitmap?> = MutableStateFlow(null)

            override suspend fun chooseImage() = ImageChoice.CANCELLED

            override suspend fun render(
                width: Int,
                height: Int,
                background: PrivacyBackground,
                text: String,
            ): ByteArray {
                events += "render ${width}x$height $background [$text]"
                return ByteArray(0)
            }
        }

    private fun TestScope.guard(settings: AppSettings) =
        PrivacyGuard(screen, host, lock, { displays }, { "默认文字" }, backgroundScope, lockSettleMillis = 0)
            .apply { applySettings(settings) }

    private suspend fun PrivacyGuard.await(active: Boolean) = state.first { it.active == active }

    @Test
    fun coversTheScreenForTheWholeSession() =
        runTest(timeout = 20.seconds) {
            val guard = guard(AppSettings(privacyScreen = true))
            guard.onSessionStarted()
            assertEquals(listOf("render 1920x1080 DAWN [默认文字]", "show [1]"), events)
            assertEquals(ControlMessage.PrivacyState(available = true, active = true), guard.state.value)
            guard.onSessionEnded()
            assertEquals("hide", events.last())
            assertEquals(ControlMessage.PrivacyState(available = false, active = false), guard.state.value)
        }

    /** 本机的设置里没有打开时，主控端发来的开关不起作用。 */
    @Test
    fun theControllerSwitchNeedsTheSetting() =
        runTest(timeout = 20.seconds) {
            val guard = guard(AppSettings(privacyScreen = false))
            guard.onSessionStarted()
            guard.request(true)
            testScheduler.advanceTimeBy(5_000)
            guard.onSessionEnded()
            assertEquals(emptyList(), events)
        }

    /** 远程维护自己的电脑时，在对方的设置里改了就该看到效果，不用断开重连。 */
    @Test
    fun changingTheSettingsTakesEffectDuringTheSession() =
        runTest(timeout = 20.seconds) {
            val guard = guard(AppSettings())
            guard.onSessionStarted()
            guard.applySettings(AppSettings(privacyScreen = true))
            guard.await(active = true)
            assertEquals(ControlMessage.PrivacyState(available = true, active = true), guard.state.value)
            guard.applySettings(AppSettings(privacyScreen = false, lockAfterControl = true))
            guard.await(active = false)
            assertEquals(ControlMessage.PrivacyState(available = false, active = false), guard.state.value)
            guard.onSessionEnded()
            assertEquals(listOf("render 1920x1080 DAWN [默认文字]", "show [1]", "hide", "lock"), events)
        }

    /** 文字是逐字输入的，只在停下来以后画一次；主控端临时撤掉的不因为改了文字又盖回去。 */
    @Test
    fun typingTheTextRedrawsOnce() =
        runTest(timeout = 20.seconds) {
            val on = AppSettings(privacyScreen = true, privacyText = "")
            val guard = guard(on)
            guard.onSessionStarted()
            events.clear()
            for (text in listOf("稍", "稍后", "稍后回来")) guard.applySettings(on.copy(privacyText = text))
            while (events.size < 2) testScheduler.advanceTimeBy(100)
            assertEquals(listOf("render 1920x1080 DAWN [稍后回来]", "show [1]"), events)
            guard.request(false)
            guard.await(active = false)
            guard.applySettings(on.copy(privacyText = "别动"))
            testScheduler.advanceTimeBy(2_000)
            assertEquals("hide", events.last())
            guard.onSessionEnded()
        }

    @Test
    fun theOtherSideCanLiftItTemporarily() =
        runTest(timeout = 20.seconds) {
            val guard = guard(AppSettings(privacyScreen = true, privacyBackground = PrivacyBackground.BLACK, privacyText = ""))
            guard.onSessionStarted()
            guard.request(false)
            guard.await(active = false)
            assertEquals(true, guard.state.value.available, "还能再盖上")
            guard.request(true)
            guard.await(active = true)
            guard.onSessionEnded()
            val render = "render 1920x1080 BLACK []"
            assertEquals(listOf(render, "show [1]", "hide", render, "show [1]", "hide"), events)
        }

    /** 先锁好再撤，桌面不会露出来；没有打开隐私屏也照样锁。 */
    @Test
    fun locksBeforeUncovering() =
        runTest(timeout = 20.seconds) {
            val covered = guard(AppSettings(privacyScreen = true, lockAfterControl = true))
            covered.onSessionStarted()
            covered.onSessionEnded()
            assertEquals(listOf("lock", "hide"), events.takeLast(2))
            events.clear()
            val plain = guard(AppSettings(lockAfterControl = true))
            plain.onSessionStarted()
            plain.onSessionEnded()
            plain.onSessionEnded()
            assertEquals(listOf("lock"), events, "一次会话只锁一次")
        }

    /** Linux：没有隐私屏，断开后照样能锁；主控端看不到临时开关。 */
    @Test
    fun locksWithoutAPrivacyScreen() =
        runTest(timeout = 20.seconds) {
            val guard = PrivacyGuard(null, null, lock, { displays }, { "" }, backgroundScope, lockSettleMillis = 0)
            guard.applySettings(AppSettings(privacyScreen = true, lockAfterControl = true))
            guard.onSessionStarted()
            assertEquals(ControlMessage.PrivacyState(available = false, active = false), guard.state.value)
            guard.request(true)
            guard.onSessionEnded()
            assertEquals(listOf("lock"), events)
        }

    @Test
    fun reportsWhenItCannotCover() =
        runTest(timeout = 20.seconds) {
            works = false
            val guard = guard(AppSettings(privacyScreen = true))
            guard.onSessionStarted()
            assertEquals(ControlMessage.PrivacyState(available = true, active = false), guard.state.value)
        }

    /** 连上时屏幕关着：对方一动鼠标就亮了，亮起后要立刻盖住。 */
    @Test
    fun coversTheScreenWhenItWakesUp() =
        runTest(timeout = 20.seconds) {
            displays = emptyList()
            val guard = guard(AppSettings(privacyScreen = true))
            guard.onSessionStarted()
            assertEquals(ControlMessage.PrivacyState(available = true, active = false), guard.state.value)
            displays = listOf(display(1))
            while (!guard.state.value.active) testScheduler.advanceTimeBy(100)
            assertEquals("show [1]", events.last())
            guard.onSessionEnded()
        }

    @Test
    fun coversDisplaysPluggedInLater() =
        runTest(timeout = 20.seconds) {
            val guard = guard(AppSettings(privacyScreen = true))
            guard.onSessionStarted()
            displays = listOf(display(1), display(2))
            while ("show [1, 2]" !in events) testScheduler.advanceTimeBy(500)
            guard.onSessionEnded()
        }

    private fun display(id: Long) = DisplayDescriptor(id, 0, 0, 1920, 1080, 60, 100, primary = id == 1L, name = "")
}
