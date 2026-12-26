package com.go.rc.core.session.link

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.DataChannelSpec
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.rtc.IceTransportPolicy
import com.go.rc.core.rtc.IceTransportPolicy.ALL
import com.go.rc.core.rtc.IceTransportPolicy.RELAY_ONLY
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.PeerRole
import com.go.rc.core.rtc.RtcDataChannel
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.RtcPeer
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.session.handshake.HandshakeEnv
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.handshake.SessionRole
import com.go.rc.core.session.handshake.realTimeHandshakeTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 走中继时在后台继续试直连、通了换过去（ADR-033）。真实引擎跑在本机回环上，由 [RelayedEngine] 把第一条连接说成中继。 */
class DirectRetryTest {
    @Test
    fun relayedLinkMovesToDirectOnceInputPauses() =
        realTimeHandshakeTest { env ->
            val pair = connectRelayed(env, RelayedEngine(rtcEngine() ?: return@realTimeHandshakeTest)) ?: return@realTimeHandshakeTest
            val relayedPeer = pair.controller.peer
            val input = assertNotNull(pair.controller.input)

            // 按住键的时候不换：直连早就建好了，也要等松开。
            input.key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            withTimeout(5_000) { while (pair.engine.connectedDirect.get() < 2) delay(20) }
            delay(1_000)
            assertEquals(ConnectionPath.RELAY, pair.path)
            assertTrue(pair.controller.peer === relayedPeer)

            input.key(usage = 0x04, pressed = false, repeat = false, modifiers = 0)
            pair.awaitDirect()
            withTimeout(5_000) { while (pair.controller.peer === relayedPeer) delay(20) }
            // 界面换过去时新连接已经有画面。
            assertTrue(
                pair.controller.peer
                    .videoStats()
                    .framesDecoded > 0,
            )
            val before =
                pair.controller.peer
                    .videoStats()
                    .framesDecoded
            withTimeout(5_000) {
                while (pair.controller.peer
                        .videoStats()
                        .framesDecoded < before + 30
                ) {
                    delay(20)
                }
            }
            // 换过去之后会话级状态照旧：输入、画质回报、采集状态。
            assertNotNull(pair.controller.input).key(usage = 0x05, pressed = true, repeat = false, modifiers = 0)
            withTimeout(5_000) { while ("key 5 true 0" !in pair.injector.events) delay(20) }
            assertEquals(listOf("key 4 true 0", "key 4 false 0", "key 5 true 0"), pair.injector.events.filter { it.startsWith("key") })
            assertTrue("releaseAll" !in pair.injector.events, "换连接不能抬起用户按着的键")
            // 全程没有显示过重连，中继那对连接已经关掉。
            assertTrue(pair.states.all { it is LinkState.Connecting || it is LinkState.Connected }, "${pair.states}")
            withTimeout(5_000) { while (pair.engine.open.get() != 2) delay(20) }
            pair.close()
        }

    @Test
    fun failedAttemptsLeaveTheRelayedLinkAloneAndKeepRetrying() =
        realTimeHandshakeTest { env ->
            val engine = RelayedEngine(rtcEngine() ?: return@realTimeHandshakeTest).apply { directWorks = false }
            val pair = connectRelayed(env, engine) ?: return@realTimeHandshakeTest
            val relayedPeer = pair.controller.peer
            withTimeout(10_000) { while (engine.createdDirect.get() < 6) delay(20) } // 两端各三次
            assertEquals(0, engine.connectedDirect.get())
            assertEquals(ConnectionPath.RELAY, pair.path)
            assertTrue(pair.controller.peer === relayedPeer)
            val before = relayedPeer.videoStats().framesDecoded
            withTimeout(5_000) { while (relayedPeer.videoStats().framesDecoded < before + 30) delay(20) }

            engine.directWorks = true
            pair.awaitDirect()
            assertTrue(pair.states.all { it is LinkState.Connecting || it is LinkState.Connected }, "${pair.states}")
            pair.close()
        }

    /** 中继断的时候直连已经建好、只是还没等到停顿：直接换过去，不用重建。 */
    @Test
    fun readyDirectLinkTakesOverWhenTheRelayDrops() =
        realTimeHandshakeTest { env ->
            val pair = connectRelayed(env, RelayedEngine(rtcEngine() ?: return@realTimeHandshakeTest)) ?: return@realTimeHandshakeTest
            assertNotNull(pair.controller.input).key(usage = 0x04, pressed = true, repeat = false, modifiers = 0)
            withTimeout(5_000) { while (pair.engine.connectedDirect.get() < 2) delay(20) }
            pair.controlled.peer.close()
            pair.awaitDirect()
            withTimeout(5_000) { pair.controlled.state.first { (it as? LinkState.Connected)?.path == ConnectionPath.LAN_DIRECT } }
            assertEquals(2, pair.engine.createdRelayed.get(), "没有重建中继连接")
            pair.close()
        }

    /** 旧版本的被控端会把第二个 offer 当成断线重连：没有声明支持就不能试。 */
    @Test
    fun oldPeersAreNeverAskedToSwitch() =
        realTimeHandshakeTest { env ->
            val engine = RelayedEngine(rtcEngine() ?: return@realTimeHandshakeTest, hideSupport = true)
            val pair = connectRelayed(env, engine) ?: return@realTimeHandshakeTest
            delay(1_500)
            assertEquals(0, engine.createdDirect.get())
            assertEquals(ConnectionPath.RELAY, pair.path)
            pair.close()
        }

    /** 强制中继：不论哪一端打开，都不能再去试直连，那会把本机地址发给对方；打开的那一端每条连接都只准走中继。 */
    @Test
    fun relayOnlyNeverTriesADirectLink() =
        realTimeHandshakeTest { env ->
            for (role in SessionRole.entries) {
                val engine = RelayedEngine(rtcEngine() ?: return@realTimeHandshakeTest)
                val pair = connectRelayed(env, engine, relayOnly = role) ?: return@realTimeHandshakeTest
                delay(1_500)
                assertEquals(0, engine.createdDirect.get(), "$role 打开时不试直连")
                assertEquals(ConnectionPath.RELAY, pair.path)
                val expected = PeerRole.entries.associateWith { if (it.name == role.name) RELAY_ONLY else ALL }
                assertEquals(expected, engine.policies.toMap(), "$role 打开")
                pair.close()
                withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }
            }
        }

    @Test
    fun directAttemptsUseStunOnlyAndSlowDown() {
        val servers =
            listOf(
                IceServerConfig(listOf("stun:a:3478", "turn:a:3478?transport=udp"), "user", "secret"),
                IceServerConfig(listOf("turns:a:5349"), "user", "secret"),
            )
        assertEquals(listOf(IceServerConfig(listOf("stun:a:3478"))), servers.withoutRelay(), "不带中继，也不带用不上的凭据")
        val timing = DirectRetryTiming(listOf(10, 20))
        assertEquals(listOf(10L, 20L, 20L), listOf(0, 1, 9).map(timing::delayAfter))
    }

    private class LinkPair(
        val engine: RelayedEngine,
        val session: SecureSession,
        val controller: PeerLink,
        val controlled: PeerLink,
        val injector: RecordingInjector,
        val states: List<LinkState>,
    ) {
        val path get() = (controller.state.value as? LinkState.Connected)?.path

        suspend fun awaitDirect() {
            withTimeout(10_000) { controller.state.first { (it as? LinkState.Connected)?.path == ConnectionPath.LAN_DIRECT } }
        }

        suspend fun close() {
            session.close()
            withTimeout(5_000) { controller.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { controlled.state.first { it == LinkState.Closed } }
            withTimeout(5_000) { while (engine.open.get() != 0) delay(20) }
        }
    }

    /** 建好一对走“中继”、已经有画面的连接；本平台没有视频实现时返回 null（没有画面就不会去试直连）。 */
    private suspend fun connectRelayed(
        env: HandshakeEnv,
        engine: RelayedEngine,
        relayOnly: SessionRole? = null,
    ): LinkPair? {
        val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD, setOf(SessionPermission.CONTROL_INPUT))).session
        val secure = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
        val servers = listOf(IceServerConfig(listOf("turn:$LOOPBACK:3478"), "user", "secret"))
        val injector = RecordingInjector()
        val timing = DirectRetryTiming(listOf(300), attemptMillis = 1_000)
        val controlled =
            PeerLink(
                secure,
                engine,
                servers,
                LOOPBACK,
                env.scope,
                VideoSource.TEST_PATTERN,
                injector,
                LocalCapabilities(DevicePlatform.MACOS),
                directRetry = timing,
                relayOnly = relayOnly == SessionRole.CONTROLLED,
            )
        val controller =
            PeerLink(
                session,
                engine,
                servers,
                LOOPBACK,
                env.scope,
                local = LocalCapabilities(DevicePlatform.WINDOWS),
                directRetry = timing,
                relayOnly = relayOnly == SessionRole.CONTROLLER,
            )
        val states = CopyOnWriteArrayList<LinkState>()
        env.scope.launch { controller.state.collect(states::add) }
        withTimeout(15_000) { controller.state.first { (it as? LinkState.Connected)?.path == ConnectionPath.RELAY } }
        withTimeout(15_000) { controlled.state.first { it is LinkState.Connected } }
        if (controlled.capture.value != CaptureStatus.STREAMING) {
            println("本平台还没有视频实现，跳过")
            session.close()
            return null
        }
        withTimeout(10_000) { while (controller.peer.videoStats().framesDecoded == 0L) delay(20) }
        return LinkPair(engine, session, controller, controlled, injector, states)
    }
}

/** 配了 TURN 的连接报告成走中继（实际仍是回环）；没有 TURN 的就是在试直连，[directWorks] 为 false 时扣下候选、连不上。 */
private class RelayedEngine(
    private val real: RtcEngine,
    private val hideSupport: Boolean = false,
) : RtcEngine by real {
    @Volatile
    var directWorks = true
    val open = AtomicInteger()
    val createdRelayed = AtomicInteger()
    val createdDirect = AtomicInteger()
    val connectedDirect = AtomicInteger()

    /** 每一端建连接时用的策略。 */
    val policies = ConcurrentHashMap<PeerRole, IceTransportPolicy>()

    override fun createPeer(
        config: PeerConfig,
        listener: PeerListener,
    ): RtcPeer {
        val direct = config.iceServers.isEmpty()
        (if (direct) createdDirect else createdRelayed).incrementAndGet()
        open.incrementAndGet()
        policies[config.role] = config.iceTransportPolicy
        val works = directWorks
        val observed =
            object : PeerListener by listener {
                override fun onLocalCandidate(
                    candidate: String,
                    mid: String,
                ) {
                    if (!direct || works) listener.onLocalCandidate(candidate, mid)
                }

                override fun onPathChanged(path: ConnectionPath) {
                    if (direct) connectedDirect.incrementAndGet()
                    listener.onPathChanged(if (direct) path else ConnectionPath.RELAY)
                }
            }
        return CountedPeer(
            real.createPeer(config.copy(iceServers = emptyList(), iceTransportPolicy = ALL), observed),
            blocked =
                direct && !works,
        )
    }

    private inner class CountedPeer(
        private val peer: RtcPeer,
        private val blocked: Boolean,
    ) : RtcPeer by peer {
        private var closed = false

        override suspend fun createOffer() = withoutCandidates(peer.createOffer())

        override suspend fun createAnswer(remoteOffer: String) = withoutCandidates(peer.createAnswer(remoteOffer))

        /** 本机收集得快，生成 SDP 时候选可能已经写在里面。 */
        private fun withoutCandidates(sdp: String): String =
            if (blocked) sdp.lines().filterNot { it.startsWith("a=candidate:") }.joinToString("\n") else sdp

        override fun openChannel(spec: DataChannelSpec): RtcDataChannel {
            val channel = peer.openChannel(spec)
            if (!hideSupport || spec != DataChannelSpec.CONTROL) return channel
            return object : RtcDataChannel by channel {
                override fun send(text: String) = channel.send(text.replace(",\"switchesLink\":true", ""))
            }
        }

        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            peer.close()
            open.decrementAndGet()
        }
    }
}
