package com.go.rc.core.session.link

import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.rtc.AudioSourceKind
import com.go.rc.core.rtc.AudioStartResult
import com.go.rc.core.rtc.NetworkState
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoDetails
import com.go.rc.core.rtc.VideoLatency
import com.go.rc.core.rtc.VideoSenderConfig
import com.go.rc.core.rtc.VideoSenderState
import com.go.rc.core.rtc.VideoStartResult
import com.go.rc.core.rtc.VideoStats
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 被控端什么时候采集声音、不行时怎么办（ADR-045）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioSharingTest {
    @Test
    fun nothingHappensUntilAsked() =
        sharing { sharing, peer ->
            assertNull(sharing.state.value)
            sharing.set(peer, on = false)
            runCurrent()
            assertEquals(AudioStateKind.OFF to 0, sharing.state.value to peer.starts)
        }

    @Test
    fun startsByItselfOnceThePermissionIsGiven() =
        sharing { sharing, peer ->
            peer.answer = AudioStartResult.PERMISSION_DENIED
            sharing.set(peer, on = true)
            runCurrent()
            assertEquals(AudioStateKind.PERMISSION_REQUIRED, sharing.state.value)
            peer.answer = AudioStartResult.FAILED // 允许了，可是没有声音设备
            advanceTimeBy(3_100)
            assertEquals(AudioStateKind.FAILED, sharing.state.value)
            peer.answer = AudioStartResult.STARTED
            advanceTimeBy(3_100)
            assertEquals(AudioStateKind.PLAYING, sharing.state.value)
            val starts = peer.starts
            advanceTimeBy(60_000)
            assertEquals(starts, peer.starts, "开始以后不再反复去开")
        }

    @Test
    fun givesUpWhenTheSystemCannot() =
        sharing { sharing, peer ->
            peer.answer = AudioStartResult.NOT_SUPPORTED
            sharing.set(peer, on = true)
            advanceTimeBy(60_000)
            assertEquals(AudioStateKind.UNSUPPORTED to 1, sharing.state.value to peer.starts)
        }

    @Test
    fun mutingStopsTheRetries() =
        sharing { sharing, peer ->
            peer.answer = AudioStartResult.FAILED
            sharing.set(peer, on = true)
            runCurrent()
            sharing.set(peer, on = false)
            advanceTimeBy(60_000)
            assertEquals(Triple(AudioStateKind.OFF, 1, 1), Triple(sharing.state.value, peer.starts, peer.stops))
        }

    /** 断线重连后在新的连接上接着放。 */
    @Test
    fun followsTheNewConnection() =
        sharing { sharing, first ->
            sharing.set(first, on = true)
            runCurrent()
            val second = FakePeer()
            sharing.set(second, on = true)
            runCurrent()
            assertEquals(listOf(1, 1), listOf(first.starts, second.starts))
        }

    private fun sharing(body: suspend TestScope.(AudioSharing, FakePeer) -> Unit) =
        runTest {
            val sharing = AudioSharing(AudioSourceKind.TONE, StandardTestDispatcher(testScheduler))
            backgroundScope.launch { sharing.run() }
            runCurrent()
            body(sharing, FakePeer())
        }

    private class FakePeer : RtcPeer {
        var answer = AudioStartResult.STARTED
        var starts = 0
        var stops = 0

        override fun startAudioSender(source: AudioSourceKind) = answer.also { starts += 1 }

        override fun stopAudioSender() {
            stops += 1
        }

        override suspend fun createOffer() = ""

        override suspend fun createAnswer(remoteOffer: String) = ""

        override suspend fun setRemoteAnswer(answer: String) = Unit

        override fun addRemoteCandidate(
            candidate: String,
            mid: String,
        ) = Unit

        override fun openChannel(spec: DataChannelSpec): RtcDataChannel = error("用不到")

        override fun remoteFingerprint(): String? = null

        override fun startVideoSender(config: VideoSenderConfig) = VideoStartResult.NOT_SUPPORTED

        override fun stopVideoSender() = Unit

        override fun requestKeyframe() = Unit

        override fun setVideoSenderTarget(
            maxLongSide: Int,
            fps: Int,
            bitrateKbps: Int,
        ) = false

        override fun videoSenderState(): VideoSenderState? = null

        override fun selectVideoSenderDisplay(displayId: Long) = false

        override fun showVideoSenderCursor(show: Boolean) = false

        override fun startVideoReceiver() = VideoStartResult.NOT_SUPPORTED

        override fun setVideoRenderTarget(renderTarget: Long) = VideoStartResult.NOT_SUPPORTED

        override fun stopVideoReceiver() = Unit

        override fun videoStats() = VideoStats()

        override fun videoDetails() = VideoDetails()

        override fun videoLatency(): VideoLatency? = null

        override fun networkState(): NetworkState? = null

        override fun close() = Unit
    }
}
