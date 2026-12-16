package com.go.rc.core.signal

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.protocol.SignalErrorCode
import com.go.rc.core.protocol.SignalMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignalClientTest {
    private val transport = FakeTransport()
    private val identity = FakeIdentity()
    private val store = InMemoryDeviceIdStore()
    private val self = DeviceId.fromBody("12345678")
    private val peer = DeviceId.fromBody("87654321")
    private val nonce = ByteArray(32) { 9 }
    private val iceServers = listOf(IceServerConfig(urls = listOf("turn:turn.example.com:3478"), username = "u", credential = "c"))

    private fun client(
        scope: CoroutineScope,
        identityStore: FakeIdentity = identity,
    ) = SignalClient(
        transport = transport,
        identity = identityStore,
        platform = DevicePlatform.MACOS,
        appVersion = "0.1.0",
        deviceIdStore = store,
        scope = scope,
        random = Random(42),
        nowMillis = { 1_000L },
    )

    /** 完成一次 hello → challenge → auth → welcome，返回服务器一侧的连接。 */
    private suspend fun TestScope.goOnline(
        client: SignalClient,
        heartbeatSeconds: Int = 25,
    ): FakeServerConnection {
        val server = transport.connections.receive()
        assertIs<SignalMessage.Hello>(server.receive())
        server.send(SignalMessage.Challenge(Base64Url.encode(nonce), serverTime = 0))
        assertIs<SignalMessage.Auth>(server.receive())
        server.send(SignalMessage.Welcome(self, iceServers, heartbeatSeconds))
        client.state.first { it is SignalState.Online }
        return server
    }

    @Test
    fun authenticatesWithSignedChallengeBoundToHostname() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://Signal.Example.com:8443")
            val server = transport.connections.receive()
            assertEquals(listOf("wss://signal.example.com:8443/v1/signal"), transport.endpoints, "应连接规范化后的 /v1/signal 地址")

            val hello = assertIs<SignalMessage.Hello>(server.receive(), "第一条消息应是 hello")
            assertEquals(1, hello.protocol)
            assertEquals(Base64Url.encode(identity.publicKey), hello.publicKey)
            assertEquals(DevicePlatform.MACOS, hello.platform)
            assertNull(hello.deviceId, "首次连接还没有设备码")

            server.send(SignalMessage.Challenge(Base64Url.encode(nonce), serverTime = 0))
            val auth = assertIs<SignalMessage.Auth>(server.receive(), "收到挑战后应回 auth")
            assertEquals(Base64Url.encode(identity.signature), auth.signature)
            val expected =
                "GoRC-signal-auth-v1".encodeToByteArray() + byteArrayOf(0) + "signal.example.com".encodeToByteArray() +
                    byteArrayOf(0) + nonce + identity.publicKey
            assertContentEquals(expected, identity.signed.single(), "签名内容必须绑定小写、不带端口的主机名")

            server.send(SignalMessage.Welcome(self, iceServers, heartbeatSeconds = 25))
            val online = client.state.first { it is SignalState.Online } as SignalState.Online
            assertEquals(self, online.deviceId)
            assertEquals(iceServers, online.iceServers)
            assertEquals(self, client.deviceId.value)
            assertEquals(self, store.ids["wss://signal.example.com:8443/v1/signal"], "分配到的设备码应按服务器记住")
        }

    @Test
    fun helloCarriesDeviceIdRememberedForThisServer() =
        runTest {
            store.ids["wss://signal.example.com/v1/signal"] = self
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = transport.connections.receive()
            val hello = assertIs<SignalMessage.Hello>(server.receive())
            assertEquals(self, hello.deviceId, "重连时应带上上次分配的设备码")
            assertEquals(self, client.deviceId.value, "离线时也应显示记住的设备码")
        }

    @Test
    fun sendsPingEachHeartbeatAndReconnectsWhenServerGoesSilent() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client, heartbeatSeconds = 25)
            val onlineAt = testScheduler.currentTime

            assertIs<SignalMessage.Ping>(server.receive(), "应按心跳周期发 ping")
            assertEquals(25_000, testScheduler.currentTime - onlineAt, "ping 间隔应等于 welcome 下发的心跳周期")

            val waiting = client.state.first { it is SignalState.WaitingToReconnect } as SignalState.WaitingToReconnect
            assertEquals(SignalFailure.HeartbeatTimeout, waiting.cause)
            assertEquals(50_000, testScheduler.currentTime - onlineAt, "两个心跳周期没收到任何消息才判定断线")
            assertEquals(1, waiting.attempt, "连上过一次后重连计数应归零")
            assertTrue(server.closedByClient, "超时后应主动关闭旧连接")

            transport.connections.receive()
            assertEquals(2, transport.endpoints.size, "退避结束后应重新连接")
        }

    @Test
    fun repliesToServerPingAndStaysOnline() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            server.send(SignalMessage.Ping(timestamp = 77))
            assertEquals(SignalMessage.Pong(timestamp = 77), server.receive())
            assertIs<SignalState.Online>(client.state.value)
        }

    @Test
    fun retriesWithGrowingBackoffWhileServerIsUnreachable() =
        runTest {
            transport.failures = 4
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val delays = mutableListOf<Long>()
            var lastAttempt = 0
            while (delays.size < 4) {
                val state = client.state.first { it is SignalState.WaitingToReconnect && it.attempt > lastAttempt }
                state as SignalState.WaitingToReconnect
                assertEquals(SignalFailure.ConnectFailed, state.cause)
                lastAttempt = state.attempt
                delays += state.delayMillis
            }
            assertEquals(1_000, delays.first(), "第一次重连等待 1 秒")
            assertTrue(delays.zipWithNext().all { (a, b) -> b >= a / 2 }, "退避应大致逐次加倍：$delays")
            assertTrue(delays.all { it in 1_000..60_000 }, "退避应在 1–60 秒之间：$delays")
            goOnline(client)
        }

    @Test
    fun lookupMatchesPresenceByRequestId() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            val result = async { client.lookup(peer) }
            val request = assertIs<SignalMessage.Lookup>(server.receive())
            assertEquals(peer, request.deviceId)
            server.send(SignalMessage.Presence(requestId = "other", deviceId = peer, online = false))
            server.send(SignalMessage.Presence(requestId = request.requestId, deviceId = peer, online = true, publicKey = "pk"))
            assertEquals(LookupResult.Online("pk"), result.await(), "只认 requestId 对应的回复")
        }

    @Test
    fun lookupReportsOfflineTimeoutAndServerErrors() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client, heartbeatSeconds = 60)

            val offline = async { client.lookup(peer) }
            val first = assertIs<SignalMessage.Lookup>(server.receive())
            server.send(SignalMessage.Presence(first.requestId, peer, online = false))
            assertEquals(LookupResult.Offline, offline.await())

            val limited = async { client.lookup(peer) }
            val second = assertIs<SignalMessage.Lookup>(server.receive())
            server.send(SignalMessage.Failure(SignalErrorCode.RATE_LIMITED, "slow down", requestId = second.requestId))
            assertEquals(LookupResult.Failed(SignalErrorCode.RATE_LIMITED), limited.await())

            val start = testScheduler.currentTime
            val silent = async { client.lookup(peer) }
            assertIs<SignalMessage.Lookup>(server.receive())
            assertEquals(LookupResult.TimedOut, silent.await(), "服务器不回复时按超时处理")
            assertEquals(10_000, testScheduler.currentTime - start, "查找超时为 10 秒（docs/01 §7.2）")
        }

    @Test
    fun lookupWithoutConnectionReturnsNotConnected() =
        runTest {
            val client = client(backgroundScope)
            assertEquals(LookupResult.NotConnected, client.lookup(peer))
        }

    @Test
    fun relayEncodesPeerMessageAndDeliversIncoming() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            val message = PeerMessage.Reject(sessionId = "s1", reason = RejectReason.BAD_PASSWORD)

            assertTrue(client.sendRelay(peer, message))
            val outgoing = assertIs<SignalMessage.Relay>(server.receive())
            assertEquals(peer, outgoing.to)
            assertNull(outgoing.from, "客户端不填 from，由服务器按已认证身份填写")
            assertTrue(!outgoing.payload.contains('='), "payload 应为无填充的 base64url")
            val decoded = Base64Url.decode(outgoing.payload)!!.decodeToString()
            assertEquals(message, ProtocolJson.decodeFromString(PeerMessage.serializer(), decoded))

            val incoming = async { client.relays.first() }
            testScheduler.runCurrent()
            server.send(SignalMessage.Relay(from = peer, payload = outgoing.payload))
            assertEquals(IncomingRelay(peer, message), incoming.await())
        }

    @Test
    fun dropsRelaysWithoutSenderOrWithBadPayload() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            val incoming = async { withTimeoutOrNull(5_000) { client.relays.first() } }
            testScheduler.runCurrent()
            server.send(SignalMessage.Relay(from = null, payload = Base64Url.encode("{}".encodeToByteArray())))
            server.send(SignalMessage.Relay(from = peer, payload = "!!!not-base64!!!"))
            server.send(SignalMessage.Relay(from = peer, payload = Base64Url.encode("{\"type\":\"nope\"}".encodeToByteArray())))
            assertNull(incoming.await(), "没有来源或无法解析的 relay 应丢弃")
            assertIs<SignalState.Online>(client.state.value, "坏消息不应断开连接")
        }

    @Test
    fun ignoresUnknownMessageTypes() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            server.sendRaw("""{"type":"from-the-future","x":1}""")
            val result = async { client.lookup(peer) }
            val request = assertIs<SignalMessage.Lookup>(server.receive())
            server.send(SignalMessage.Presence(request.requestId, peer, online = true))
            assertEquals(LookupResult.Online(null), result.await(), "未知类型的消息应忽略而不是断开")
        }

    @Test
    fun serverErrorsOutsideLookupsAreReported() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            val error = async { client.errors.first() }
            testScheduler.runCurrent()
            server.send(SignalMessage.Failure(SignalErrorCode.DEVICE_OFFLINE, "offline"))
            assertEquals(SignalErrorCode.DEVICE_OFFLINE, error.await().code)
        }

    @Test
    fun unsupportedProtocolStopsRetrying() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = transport.connections.receive()
            server.receive()
            server.send(SignalMessage.Failure(SignalErrorCode.PROTOCOL_UNSUPPORTED, "upgrade"))
            val failed = client.state.first { it is SignalState.Failed } as SignalState.Failed
            assertEquals(SignalFailure.Rejected(SignalErrorCode.PROTOCOL_UNSUPPORTED), failed.cause)
        }

    @Test
    fun authFailureIsRetried() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = transport.connections.receive()
            server.receive()
            server.send(SignalMessage.Challenge(Base64Url.encode(nonce), 0))
            server.receive()
            server.send(SignalMessage.Failure(SignalErrorCode.AUTH_FAILED, "bad signature"))
            val waiting = client.state.first { it is SignalState.WaitingToReconnect } as SignalState.WaitingToReconnect
            assertEquals(SignalFailure.Rejected(SignalErrorCode.AUTH_FAILED), waiting.cause)
        }

    @Test
    fun handshakeTimesOutWhenServerNeverChallenges() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            transport.connections.receive().receive()
            val waiting = client.state.first { it is SignalState.WaitingToReconnect } as SignalState.WaitingToReconnect
            assertEquals(SignalFailure.HandshakeTimeout, waiting.cause)
        }

    @Test
    fun unusableIdentityFailsWithoutRetry() =
        runTest {
            val client = client(backgroundScope, FakeIdentity(failing = true))
            client.start("wss://signal.example.com")
            transport.connections.receive()
            val failed = client.state.first { it is SignalState.Failed } as SignalState.Failed
            assertEquals(SignalFailure.IdentityUnavailable, failed.cause)
        }

    @Test
    fun insecureUrlToPublicHostFailsImmediately() =
        runTest {
            val client = client(backgroundScope)
            client.start("ws://203.0.113.7:21880")
            assertEquals(SignalState.Failed(SignalFailure.InvalidUrl(SignalUrlError.INSECURE_PUBLIC_HOST)), client.state.value)
            assertTrue(transport.endpoints.isEmpty(), "不合规的地址不应发起连接")
        }

    @Test
    fun serverHangUpTriggersReconnectAndFailsPendingLookups() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            val pending = async { client.lookup(peer) }
            assertIs<SignalMessage.Lookup>(server.receive())
            server.hangUp()
            assertEquals(LookupResult.NotConnected, pending.await(), "连接断开时未完成的查询应立即结束")
            val waiting = client.state.first { it is SignalState.WaitingToReconnect } as SignalState.WaitingToReconnect
            assertEquals(SignalFailure.ConnectionClosed, waiting.cause)
        }

    @Test
    fun stopDisconnectsAndReturnsToIdle() =
        runTest {
            val client = client(backgroundScope)
            client.start("wss://signal.example.com")
            val server = goOnline(client)
            client.stop()
            testScheduler.runCurrent()
            assertEquals(SignalState.Idle, client.state.value)
            assertTrue(server.closedByClient, "停止时应关闭连接")
            assertEquals(LookupResult.NotConnected, client.lookup(peer))
            assertNull(client.deviceId.value)
        }
}
