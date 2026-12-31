@file:OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)

package com.go.rc.ui.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.IntSize
import com.go.rc.core.protocol.realtime.PointerButton
import com.go.rc.core.protocol.realtime.RealtimeCodec
import com.go.rc.core.protocol.realtime.RealtimeEvent
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.session.link.InputSender
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 触屏手势翻译成的鼠标操作。手指按真实触屏那样一根一根地落下、抬起。 */
class TouchRemoteGesturesTest {
    @Test
    fun oneFingerTapIsALeftClick() =
        TouchInputMode.entries.forEach { mode ->
            assertEquals(click(PointerButton.LEFT), Gesture(mode).apply { tap(listOf(LEFT_FINGER)) }.buttons, "$mode")
        }

    @Test
    fun twoFingerTapIsARightClick() =
        TouchInputMode.entries.forEach { mode ->
            assertEquals(click(PointerButton.RIGHT), Gesture(mode).apply { tap(listOf(LEFT_FINGER, RIGHT_FINGER)) }.buttons, "$mode")
        }

    @Test
    fun pictureStaysZoomedAfterThePinchEnds() =
        TouchInputMode.entries.forEach { mode ->
            val gesture = Gesture(mode)
            gesture.press(listOf(LEFT_FINGER, RIGHT_FINGER))
            repeat(5) { gesture.move(listOf(LEFT_FINGER - Offset(15f * (it + 1), 0f), RIGHT_FINGER + Offset(15f * (it + 1), 0f))) }
            val zoomed = gesture.viewport.zoom
            assertTrue(zoomed > 1.5f, "$mode 应该放大了：$zoomed")
            gesture.release()
            assertEquals(zoomed, gesture.viewport.zoom, "$mode 抬手后保持放大")
            assertEquals(emptyList(), gesture.buttons, "$mode 捏合不是点击")
        }

    /** 按够半秒震一下；这时松手是右键。 */
    @Test
    fun holdingThenLiftingIsARightClick() =
        TouchInputMode.entries.forEach { mode ->
            val gesture = Gesture(mode)
            gesture.press(listOf(LEFT_FINGER))
            gesture.hold()
            assertEquals(1, gesture.longPresses, "$mode 震一下")
            assertEquals(emptyList(), gesture.buttons, "$mode 松手之前还不知道是右键还是拖拽")
            gesture.release()
            assertEquals(click(PointerButton.RIGHT), gesture.buttons, "$mode")
        }

    @Test
    fun holdingThenMovingDragsWithTheLeftButton() =
        TouchInputMode.entries.forEach { mode ->
            val gesture = Gesture(mode)
            gesture.press(listOf(LEFT_FINGER))
            gesture.hold()
            gesture.move(listOf(LEFT_FINGER + Offset(60f, 0f)))
            assertEquals(listOf(PointerButton.LEFT to true), gesture.buttons, "$mode 拖动时一直按着")
            gesture.release()
            assertEquals(click(PointerButton.LEFT), gesture.buttons, "$mode")
        }

    /** 对方是手机时右键是“返回”：长按必须是手指一直按着，不能让人退出当前页面。 */
    @Test
    fun holdingOnAPhoneKeepsTheFingerDown() =
        TouchInputMode.entries.forEach { mode ->
            val gesture = Gesture(mode, remoteIsTouch = true)
            gesture.press(listOf(LEFT_FINGER))
            gesture.hold()
            assertEquals(listOf(PointerButton.LEFT to true), gesture.buttons, "$mode 按着")
            gesture.release()
            assertEquals(click(PointerButton.LEFT), gesture.buttons, "$mode")
        }

    @Test
    fun toolbarRightClickActsAtOnceOnTheTrackpad() {
        val gesture = Gesture(TouchInputMode.TRACKPAD)
        gesture.toolbarRightClick()
        assertEquals(click(PointerButton.RIGHT), gesture.buttons)
        gesture.tap(listOf(LEFT_FINGER))
        assertEquals(click(PointerButton.RIGHT) + click(PointerButton.LEFT), gesture.buttons, "之后的点击照常")
    }

    @Test
    fun toolbarRightClickAppliesToTheNextDirectTouchOnly() {
        val gesture = Gesture(TouchInputMode.DIRECT)
        gesture.toolbarRightClick()
        assertEquals(emptyList(), gesture.buttons, "等用户点画面")
        gesture.tap(listOf(LEFT_FINGER))
        gesture.tap(listOf(LEFT_FINGER))
        assertEquals(click(PointerButton.RIGHT) + click(PointerButton.LEFT), gesture.buttons)
        gesture.toolbarRightClick()
        gesture.toolbarRightClick()
        gesture.tap(listOf(LEFT_FINGER))
        assertEquals(click(PointerButton.LEFT), gesture.buttons.takeLast(2), "再按一次取消")
    }

    /** 从屏幕边缘滑动返回时，系统会收走手势并补发一个已消费的抬起：不能在对方那里点一下。 */
    @Test
    fun gestureTakenOverByTheSystemIsNotAClick() =
        TouchInputMode.entries.forEach { mode ->
            val gesture = Gesture(mode)
            gesture.press(listOf(LEFT_FINGER))
            gesture.cancel()
            assertEquals(emptyList(), gesture.buttons, "$mode")
            gesture.tap(listOf(LEFT_FINGER))
            assertEquals(click(PointerButton.LEFT), gesture.buttons, "$mode 之后照常")
        }

    private fun click(button: PointerButton) = listOf(button to true, button to false)

    private class Gesture(
        private val mode: TouchInputMode,
        remoteIsTouch: Boolean = false,
    ) {
        val buttons = mutableListOf<Pair<PointerButton, Boolean>>()
        val viewport =
            Viewport().apply {
                container = Size(SIZE.toFloat(), SIZE.toFloat())
                video = IntSize(SIZE, SIZE)
            }
        var longPresses = 0
        private val input = recordingSender()
        private val pointer = TouchPointer()

        /** 长按计时用虚拟时间，测试不用真的等。 */
        private val clock = TestCoroutineScheduler()
        private val scene =
            ImageComposeScene(SIZE, SIZE, coroutineContext = UnconfinedTestDispatcher(clock)) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (cancelling) event.changes.forEach { it.consume() }
                                }
                            }
                        }.pointerInput(Unit) {
                            handleGestures(mode, input, remoteIsTouch, viewport, pointer, onLongPress = { longPresses++ }, onTouch = {})
                        },
                )
            }
        private var fingers = emptyList<Offset>()
        private var time = 0L
        private var cancelling = false

        fun toolbarRightClick() = pointer.toolbarRightClick(mode, input)

        /** 系统收走手势：与 Compose 收到取消时一样，应用看到的是一个已被消费的抬起。 */
        fun cancel() {
            cancelling = true
            release()
            cancelling = false
        }

        /** 按住不动，超过长按的时间。 */
        fun hold() {
            clock.advanceTimeBy(HOLD_MILLIS)
            time += HOLD_MILLIS
        }

        fun tap(at: List<Offset>) {
            press(at)
            release()
        }

        fun press(at: List<Offset>) =
            at.forEach {
                fingers = fingers + it
                send(PointerEventType.Press, fingers.size)
            }

        fun move(to: List<Offset>) {
            fingers = to
            send(PointerEventType.Move, fingers.size)
        }

        fun release() {
            while (fingers.isNotEmpty()) {
                send(PointerEventType.Release, fingers.size - 1)
                fingers = fingers.dropLast(1)
            }
        }

        /** 前 [down] 根手指还按着。 */
        private fun send(
            type: PointerEventType,
            down: Int,
        ) {
            val pointers =
                fingers.mapIndexed { index, at -> ComposeScenePointer(PointerId(index.toLong()), at, index < down, PointerType.Touch) }
            scene.render(time * NANOS_PER_MILLI)
            scene.sendPointerEvent(type, pointers, timeMillis = time)
            scene.render(time * NANOS_PER_MILLI)
            time += 20
        }

        /** 只记下按钮事件的 [InputSender]：它的构造只对会话层开放，这里经反射创建，连接换成假的。 */
        private fun recordingSender(): InputSender {
            val channel =
                fake<RtcDataChannel> { name, arguments ->
                    if (name == "send") {
                        val event = RealtimeCodec.decode(arguments[0] as ByteArray)?.event
                        if (event is RealtimeEvent.PointerButtonChange) buttons += event.button to event.pressed
                    }
                    null
                }
            val peer = fake<RtcPeer> { name, _ -> channel.takeIf { name == "openChannel" } }
            val constructor = InputSender::class.java.declaredConstructors.single { it.parameterCount == 2 }
            constructor.isAccessible = true
            return constructor.newInstance(peer, null) as InputSender
        }

        private inline fun <reified T> fake(crossinline answer: (name: String, arguments: Array<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, arguments ->
                answer(method.name, arguments ?: emptyArray())
                    ?: when (method.returnType) {
                        java.lang.Boolean.TYPE -> true
                        java.lang.Long.TYPE -> 0L
                        java.lang.Integer.TYPE -> 0
                        else -> null
                    }
            } as T
    }

    private companion object {
        const val SIZE = 400
        const val HOLD_MILLIS = 700L
        const val NANOS_PER_MILLI = 1_000_000L
        val LEFT_FINGER = Offset(150f, 200f)
        val RIGHT_FINGER = Offset(250f, 200f)
    }
}
