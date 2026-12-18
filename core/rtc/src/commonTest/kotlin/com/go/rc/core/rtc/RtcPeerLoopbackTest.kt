package com.go.rc.core.rtc

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.ChannelFormat
import com.go.rc.core.protocol.DataChannelSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 两个对端在 127.0.0.1 上经原生引擎建链（桌面 jvmTest 走 JNI，iOS 模拟器走 cinterop）：
 * SDP 与候选经“信令”协程转发，5 条预协商通道双向收发，对端指纹与已交换 SDP 一致；支持视频的平台再用合成画面推流并解码。
 * 没有原生引擎的平台（Web、Android 主机测试）以及本机未构建引擎时 [rtcEngineUnderTest] 返回 null，测试直接结束。
 */
class RtcPeerLoopbackTest {
    @Test
    fun peersConnectAndExchangeMessagesOnAllChannels() =
        runTest(timeout = 60.seconds) {
            val engine = rtcEngineUnderTest() ?: return@runTest
            // runTest 的虚拟时间会让等待外部事件的 withTimeout 立即超时，等待放到真实时间的调度器上。
            withContext(Dispatchers.Default) {
                withTimeout(45.seconds) { exercise(engine) }
            }
        }

    private suspend fun CoroutineScope.exercise(engine: RtcEngine) {
        val controllerEvents = PeerEvents("主控端")
        val controlledEvents = PeerEvents("被控端")
        val controller = engine.createPeer(loopbackConfig(PeerRole.CONTROLLER), controllerEvents)
        val controlled = engine.createPeer(loopbackConfig(PeerRole.CONTROLLED), controlledEvents)
        try {
            val controllerChannels = DataChannelSpec.entries.associateWith { ChannelEvents().also(controller.openChannel(it)::setListener) }
            val controlledChannels = DataChannelSpec.entries.associateWith { ChannelEvents().also(controlled.openChannel(it)::setListener) }
            // 模拟信令：候选与 SDP 走同一条“通道”，但候选可能先于 answer 到达，引擎应暂存。
            val forwarders =
                listOf(
                    launch { for ((candidate, mid) in controllerEvents.candidates) controlled.addRemoteCandidate(candidate, mid) },
                    launch { for ((candidate, mid) in controlledEvents.candidates) controller.addRemoteCandidate(candidate, mid) },
                )

            val offer = controller.createOffer()
            assertTrue("m=video" in offer && "a=recvonly" in offer, "offer 应带 recvonly 的视频")
            val answer = controlled.createAnswer(offer)
            assertTrue("a=sendonly" in answer, "answer 的视频应为 sendonly")
            controller.setRemoteAnswer(answer)

            controllerEvents.connected.await()
            controlledEvents.connected.await()
            assertEquals(ConnectionPath.LAN_DIRECT, controllerEvents.path.first { it == ConnectionPath.LAN_DIRECT })
            (controllerChannels.values + controlledChannels.values).forEach { it.opened.await() }

            assertEquals(fingerprintOf(answer), controller.remoteFingerprint(), "主控端看到的对端指纹应与 answer 一致")
            assertEquals(fingerprintOf(offer), controlled.remoteFingerprint(), "被控端看到的对端指纹应与 offer 一致")

            for (spec in DataChannelSpec.entries) {
                assertTrue(send(controller.openChannel(spec), "c2s-${spec.label}"), "${spec.label} 发送失败")
                assertTrue(send(controlled.openChannel(spec), "s2c-${spec.label}"), "${spec.label} 发送失败")
            }
            for (spec in DataChannelSpec.entries) {
                assertEquals(expected(spec, "c2s-${spec.label}"), controlledChannels.getValue(spec).messages.receive())
                assertEquals(expected(spec, "s2c-${spec.label}"), controllerChannels.getValue(spec).messages.receive())
            }

            println("对端连接：已连通，5 条通道双向收发完成，链路 ${controllerEvents.path.value}")
            exerciseVideo(controller, controlled)
            forwarders.forEach { it.cancel() }
        } finally {
            controller.close()
            controlled.close()
        }
        // 关闭后发送返回 false，重复关闭无副作用。
        assertFalse(controller.openChannel(DataChannelSpec.CONTROL).send("late"))
        controller.close()
    }

    // 合成画面不需要屏幕录制权限。桌面能收能发；移动端（Android、iOS，B8）只能收，没有视频源，只验证接收器能启动；
    // 两样都没有的平台返回 NOT_SUPPORTED。
    private suspend fun exerciseVideo(
        controller: RtcPeer,
        controlled: RtcPeer,
    ) {
        val receiving = controller.startVideoReceiver()
        if (receiving == VideoStartResult.NOT_SUPPORTED) return
        assertEquals(VideoStartResult.STARTED, receiving)
        assertEquals(VideoStartResult.FAILED, controller.startVideoSender(testPattern), "主控端不应能推流")
        val sending = controlled.startVideoSender(testPattern)
        if (sending == VideoStartResult.NOT_SUPPORTED) {
            println("视频：本平台只能接收（主控端），跳过推流")
            controller.stopVideoReceiver()
            return
        }
        assertEquals(VideoStartResult.STARTED, sending)
        var stats = controller.videoStats()
        while (stats.framesDecoded < 10) {
            delay(50)
            stats = controller.videoStats()
        }
        println("视频：解码 ${stats.framesDecoded} 帧，丢弃 ${stats.framesDropped} 帧，${stats.width}×${stats.height}")
        assertEquals(640, stats.width)
        assertEquals(360, stats.height)
        assertTrue(controlled.videoStats().keyframesSent >= 1, "被控端应至少发出一个关键帧")
        controlled.stopVideoSender()
        controller.stopVideoReceiver()
    }

    private fun send(
        channel: RtcDataChannel,
        message: String,
    ): Boolean = if (channel.spec.format == ChannelFormat.JSON) channel.send(message) else channel.send(message.encodeToByteArray())

    private fun expected(
        spec: DataChannelSpec,
        message: String,
    ): String = if (spec.format == ChannelFormat.JSON) "text:$message" else "binary:$message"

    private fun fingerprintOf(sdp: String): String? =
        sdp
            .lineSequence()
            .firstOrNull { it.startsWith("a=fingerprint:") }
            ?.removePrefix("a=fingerprint:")
            ?.trim()

    private fun loopbackConfig(role: PeerRole) = PeerConfig(iceServers = emptyList(), role = role, bindAddress = "127.0.0.1")

    private val testPattern = VideoSenderConfig(source = VideoSource.TEST_PATTERN, maxLongSide = 640, fps = 30, bitrateKbps = 2_000)
}

private class PeerEvents(
    private val name: String,
) : PeerListener {
    val candidates = Channel<Pair<String, String>>(Channel.UNLIMITED)
    val connected = CompletableDeferred<Unit>()
    val path = MutableStateFlow<ConnectionPath?>(null)

    override fun onLocalCandidate(
        candidate: String,
        mid: String,
    ) {
        candidates.trySend(candidate to mid)
    }

    override fun onStateChanged(state: PeerState) {
        if (state == PeerState.CONNECTED) connected.complete(Unit)
        if (state == PeerState.FAILED) connected.completeExceptionally(AssertionError("$name 连接失败"))
    }

    override fun onPathChanged(path: ConnectionPath) {
        this.path.value = path
    }
}

private class ChannelEvents : DataChannelListener {
    val opened = CompletableDeferred<Unit>()
    val messages = Channel<String>(Channel.UNLIMITED)

    override fun onOpen() {
        opened.complete(Unit)
    }

    override fun onBinary(bytes: ByteArray) {
        messages.trySend("binary:" + bytes.decodeToString())
    }

    override fun onText(text: String) {
        messages.trySend("text:$text")
    }

    override fun onClosed() = Unit
}

/** 当前平台可测试的引擎；没有原生引擎或本机未构建时返回 null。 */
expect fun rtcEngineUnderTest(): RtcEngine?
