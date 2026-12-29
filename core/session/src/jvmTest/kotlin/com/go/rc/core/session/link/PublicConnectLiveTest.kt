package com.go.rc.core.session.link

import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.rtc.VideoSource
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.handshake.Base64Url
import com.go.rc.core.session.handshake.ControlledEndpoint
import com.go.rc.core.session.handshake.ControllerHandshake
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.LocalDevice
import com.go.rc.core.session.handshake.MemorySecretStore
import com.go.rc.core.session.handshake.MemoryTrust
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.PeerEnvelope
import com.go.rc.core.session.handshake.PeerHub
import com.go.rc.core.session.handshake.PeerTransport
import com.go.rc.core.signal.LookupResult
import com.go.rc.core.signal.PublicServers
import com.go.rc.core.signal.PublicSignalClient
import com.go.rc.core.signal.PublicSignalConfig
import com.go.rc.core.signal.SignalState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * 只靠真实的公共服务器从找人走到解出画面（不是自动化测试：依赖别人的服务器与本机网络）：
 * `GORC_PUBLIC_SERVERS=1 ./gradlew :core:session:jvmTest --tests '*PublicConnectLiveTest*'`。
 * 两端在同一台电脑上，选中的多半是主机候选；验证的是握手、SDP 与候选都能经公共服务器送到。
 */
class PublicConnectLiveTest {
    @Test
    fun connectsThroughPublicServersOnly() {
        if (System.getenv("GORC_PUBLIC_SERVERS") != "1") return
        val meeting = PublicServers.meeting.filter { server -> (System.getenv("GORC_PUBLIC_IDS") ?: "emqx").split(',').contains(server.id) }
        runBlocking(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val crypto = platformCryptoProvider()
            val engine = requireNotNull(platformRtcEngine())
            val hostIdentity = platformIdentityKeyStore(MemorySecretStore())
            val guestIdentity = platformIdentityKeyStore(MemorySecretStore())
            val hostSignal = PublicSignalClient(crypto, hostIdentity, scope)
            val guestSignal = PublicSignalClient(crypto, guestIdentity, scope)
            val ice = listOf(IceServerConfig(listOf(PublicServers.stun.first().url)))
            try {
                withTimeout(60_000) {
                    hostSignal.start(PublicSignalConfig(meeting, emptyList(), acceptsConnections = true))
                    guestSignal.start(PublicSignalConfig(meeting, emptyList(), acceptsConnections = false))
                    val hostId = assertIs<SignalState.Online>(hostSignal.state.first { it is SignalState.Online }).deviceId
                    guestSignal.state.first { it is SignalState.Online }
                    val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())
                    val endpoint =
                        ControlledEndpoint(
                            hub = PeerHub(PublicTransport(hostSignal), scope),
                            crypto = crypto,
                            local = LocalDevice(hostIdentity, "被控端", DevicePlatform.MACOS) { hostSignal.deviceId.value },
                            scope = scope,
                            passwordVerifier = { record },
                            approval = { Approval(it.requested) },
                            trust = MemoryTrust(),
                        )
                    endpoint.start()
                    scope.launch {
                        val session = endpoint.activeSession.first { it != null } ?: return@launch
                        PeerLink(
                            session,
                            engine,
                            ice,
                            null,
                            scope,
                            VideoSource.TEST_PATTERN,
                            null,
                            local = LocalCapabilities(DevicePlatform.MACOS),
                        )
                    }

                    val started = System.nanoTime()

                    fun elapsed() = (System.nanoTime() - started) / 1_000_000
                    val found = assertIs<LookupResult.Online>(guestSignal.lookup(hostId))
                    println("找到对方 ${elapsed()} ms")
                    val handshake =
                        ControllerHandshake(
                            PeerHub(PublicTransport(guestSignal), scope),
                            crypto,
                            LocalDevice(guestIdentity, "主控端", DevicePlatform.MACOS) { guestSignal.deviceId.value },
                            scope,
                        )
                    val key = requireNotNull(Base64Url.decode(requireNotNull(found.publicKey)))
                    val outcome = handshake.connect(PeerAddress.Relay(hostId), key, PASSWORD, setOf(SessionPermission.VIEW_SCREEN))
                    val session = assertIs<HandshakeOutcome.Established>(outcome, outcome.toString()).session
                    println("握手完成 ${elapsed()} ms")
                    val link = PeerLink(session, engine, ice, null, scope, local = LocalCapabilities(DevicePlatform.MACOS))
                    val connected = assertIs<LinkState.Connected>(link.state.first { it is LinkState.Connected || it == LinkState.Closed })
                    println("媒体连接建成 ${elapsed()} ms（${connected.path}）")
                    while (link.peer.videoStats().framesDecoded < 30) delay(50)
                    println("解出 30 帧 ${elapsed()} ms")
                }
            } finally {
                hostSignal.close()
                guestSignal.close()
                scope.cancel()
            }
        }
    }

    private class PublicTransport(
        private val signal: PublicSignalClient,
    ) : PeerTransport {
        override suspend fun send(
            to: PeerAddress,
            message: PeerMessage,
        ): Boolean = (to as? PeerAddress.Relay)?.let { signal.sendRelay(it.deviceId, message) } ?: false

        override val incoming = signal.relays.map { PeerEnvelope(PeerAddress.Relay(it.from), it.message) }
    }

    private companion object {
        const val PASSWORD = "k7m2p9qx"
    }
}
