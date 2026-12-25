@file:OptIn(ExperimentalForeignApi::class)

package com.go.rc.core.rtc

import com.go.rc.core.engine.cinterop.GORC_SCREEN_FEED_ACTIVE
import com.go.rc.core.engine.cinterop.GORC_SCREEN_FEED_IDLE
import com.go.rc.core.engine.cinterop.GORC_SCREEN_FEED_NONE
import com.go.rc.core.engine.cinterop.gorc_screen_feed_set_state
import com.go.rc.core.engine.cinterop.gorc_screen_frame_submit
import com.go.rc.core.log.ConsoleLogSink
import com.go.rc.core.log.Log
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.posix.memset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 宿主送来的画面（ADR-032）：模拟器里不能真的采集屏幕，这里直接把画面送进引擎，走完编码、传输与解码。
 */
class ScreenFeedTest {
    @Test
    fun framesReachTheControllerUpright() =
        runBlocking(Dispatchers.Default) {
            Log.addSink(ConsoleLogSink)
            val engine = checkNotNull(platformRtcEngine())
            assertNull(engine.screenCapturePermission(request = false), "宿主没有声明能送画面时不能被控")
            gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
            assertEquals(false, engine.screenCapturePermission(request = false), "能共享，还没有得到允许")
            val controllerEvents = Events()
            val controlledEvents = Events()
            val controller = engine.createPeer(config(PeerRole.CONTROLLER), controllerEvents)
            val controlled = engine.createPeer(config(PeerRole.CONTROLLED), controlledEvents)
            val forwarders =
                listOf(
                    launch { for ((candidate, mid) in controllerEvents.candidates) controlled.addRemoteCandidate(candidate, mid) },
                    launch { for ((candidate, mid) in controlledEvents.candidates) controller.addRemoteCandidate(candidate, mid) },
                )
            try {
                withTimeout(30_000) {
                    val offer = controller.createOffer()
                    controller.setRemoteAnswer(controlled.createAnswer(offer))
                    controllerEvents.connected.await()
                    controlledEvents.connected.await()
                    assertEquals(VideoStartResult.STARTED, controller.startVideoReceiver())

                    assertEquals(VideoStartResult.PERMISSION_DENIED, controlled.startVideoSender(VideoSenderConfig()))
                    gorc_screen_feed_set_state(GORC_SCREEN_FEED_ACTIVE)
                    assertEquals(true, engine.screenCapturePermission(request = false))

                    // 屏幕静止时只来过一帧，而且早于主控端连上：也要能出画面。
                    submit(width = 1170, height = 2532, orientation = UP)
                    val sender = VideoSenderConfig(maxLongSide = 1280, fps = 30, bitrateKbps = 4_000)
                    assertEquals(VideoStartResult.STARTED, controlled.startVideoSender(sender))
                    awaitSize(controller, controlled, 590, 1280)
                    assertEquals(1170 to 2532, engine.displays().single().let { it.width to it.height })

                    // 横屏时系统给的仍是竖着的缓冲，只标注方向：对方看到的应当是转正后的横屏。
                    submit(width = 1170, height = 2532, orientation = LEFT)
                    awaitSize(controller, controlled, 1280, 590)

                    // 改画质后按新尺寸重编，不用等屏幕变化。
                    assertTrue(controlled.setVideoSenderTarget(maxLongSide = 640, fps = 30, bitrateKbps = 1_000))
                    awaitSize(controller, controlled, 640, 296)
                }
            } finally {
                forwarders.forEach { it.cancel() }
                controller.close()
                controlled.close()
                gorc_screen_feed_set_state(GORC_SCREEN_FEED_NONE)
            }
            assertNull(engine.screenCapturePermission(request = false))
        }

    private suspend fun awaitSize(
        controller: RtcPeer,
        controlled: RtcPeer,
        width: Int,
        height: Int,
    ) {
        var last = controller.videoStats()
        try {
            withTimeout(8_000) {
                while (last.width != width || last.height != height) {
                    delay(30)
                    last = controller.videoStats()
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("应收到 $width×$height，实际 $last；发送端 ${controlled.videoStats()} ${controlled.videoSenderState()}", e)
        }
    }

    private fun submit(
        width: Int,
        height: Int,
        orientation: Int,
    ) = memScoped {
        val out = alloc<CVPixelBufferRefVar>()
        val attributes: CFDictionaryRef? = CFDictionaryCreateMutable(null, 0, null, null)
        CVPixelBufferCreate(
            null,
            width.toULong(),
            height.toULong(),
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            attributes,
            out.ptr,
        )
        val buffer: CVPixelBufferRef = checkNotNull(out.value)
        CVPixelBufferLockBaseAddress(buffer, 0u)
        for (plane in 0uL..1uL) {
            val rows = if (plane == 0uL) height else height / 2
            memset(
                CVPixelBufferGetBaseAddressOfPlane(buffer, plane),
                if (plane == 0uL) 90 else 128,
                CVPixelBufferGetBytesPerRowOfPlane(buffer, plane) * rows.toULong(),
            )
        }
        CVPixelBufferUnlockBaseAddress(buffer, 0u)
        gorc_screen_frame_submit(buffer, orientation)
        CVPixelBufferRelease(buffer)
    }

    private fun config(role: PeerRole) = PeerConfig(iceServers = emptyList(), role = role, bindAddress = "127.0.0.1")

    private class Events : PeerListener {
        val connected = CompletableDeferred<Unit>()
        val candidates = Channel<Pair<String, String>>(Channel.UNLIMITED)

        override fun onLocalCandidate(
            candidate: String,
            mid: String,
        ) {
            candidates.trySend(candidate to mid)
        }

        override fun onStateChanged(state: PeerState) {
            if (state == PeerState.CONNECTED) connected.complete(Unit)
        }

        override fun onPathChanged(path: com.go.rc.core.model.ConnectionPath) = Unit
    }

    /** CGImagePropertyOrientation 的取值。 */
    private companion object {
        const val UP = 1
        const val LEFT = 8
    }
}
