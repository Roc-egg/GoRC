package com.go.rc.core.signal

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.AuthMethod
import com.go.rc.core.protocol.PeerIdentity
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PublicSignalClientTest {
    private val first = PublicMeetingServer("a", "甲", PublicRegion.GLOBAL, listOf("wss://a"))
    private val second = PublicMeetingServer("b", "乙", PublicRegion.GLOBAL, listOf("wss://b-blocked", "wss://b"))
    private val config =
        PublicClientConfig(
            connectTimeoutMillis = 2_000,
            lookupTimeoutMillis = 1_500,
            lookupRetryMillis = listOf(0, 200, 300),
            backoffBaseMillis = 50,
            backoffMaxMillis = 100,
        )

    @Test
    fun findsTheOtherDeviceAndTalksBothWays() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers()
            val host = device(crypto, brokers)
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(first))
            // 主控端（如网页）自己不能被控，也要能收到回信。
            val guestId = guest.online(listOf(first), acceptsConnections = false)
            assertNotEquals(hostId, guestId)

            val found = assertIs<LookupResult.Online>(guest.client.lookup(hostId))
            assertEquals(Base64Url.encode(host.identity.publicKey()), found.publicKey)

            val atHost =
                async(start = CoroutineStart.UNDISPATCHED) {
                    host.client.relays
                        .take(20)
                        .toList()
                }
            repeat(20) { assertTrue(guest.client.sendRelay(hostId, message("m$it"))) }
            val received = withTimeout(10_000) { atHost.await() }
            assertEquals(List(20) { "m$it" }, received.map { it.message.sessionId }, "会话消息要按顺序到达")
            assertTrue(received.all { it.from == guestId })

            val atGuest = async(start = CoroutineStart.UNDISPATCHED) { guest.client.relays.first() }
            assertTrue(host.client.sendRelay(guestId, message("回信")))
            assertEquals(IncomingRelay(hostId, message("回信")), withTimeout(10_000) { atGuest.await() })
        }

    /** 服务器（以及订阅了全部主题的任何人）看不到设备码、公钥与内容。 */
    @Test
    fun serversSeeOnlyOpaqueTopicsAndCiphertext() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers()
            val host = device(crypto, brokers)
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(first))
            guest.online(listOf(first))
            assertIs<LookupResult.Online>(guest.client.lookup(hostId))
            guest.client.sendRelay(hostId, message("会话编号"))
            val seen = brokers.seen.toList()
            assertTrue(seen.size >= 3)
            for ((topic, payload) in seen) {
                assertFalse(hostId.value in topic)
                val text = payload.decodeToString()
                assertFalse(hostId.value in text || "会话编号" in text || "requestId" in text || "topic" in text)
            }
        }

    @Test
    fun meetsOnAnyServerBothHaveChosen() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers().apply { down += "wss://b-blocked" }
            val host = device(crypto, brokers)
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(second))
            guest.online(listOf(first, second))
            withTimeout(5_000) { guest.client.links.first { links -> links.values.all { it is PublicLinkState.Online } } }
            assertIs<LookupResult.Online>(guest.client.lookup(hostId), "第一个地址连不上时换备用地址")

            val stranger = device(crypto, brokers)
            stranger.online(listOf(first))
            assertEquals(LookupResult.TimedOut, stranger.client.lookup(hostId), "没有共同的服务器就找不到")
            assertFalse(stranger.client.sendRelay(hostId, message("x")), "没找到之前不能发")
        }

    @Test
    fun asksAgainWhenTheQuestionIsLost() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers()
            val host = device(crypto, brokers)
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(first))
            guest.online(listOf(first))
            brokers.dropNext = true
            assertIs<LookupResult.Online>(guest.client.lookup(hostId))
        }

    @Test
    fun keepsWorkingAfterTheServerDropsEveryone() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers()
            val host = device(crypto, brokers)
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(first))
            val guestId = guest.online(listOf(first))
            assertIs<LookupResult.Online>(guest.client.lookup(hostId))
            brokers.disconnectAll("wss://a")
            withTimeout(5_000) { host.client.state.first { it !is SignalState.Online } }
            withTimeout(5_000) { host.client.state.first { it is SignalState.Online } }
            withTimeout(5_000) { guest.client.state.first { it is SignalState.Online } }
            // 会话中断线重连（ADR-025）靠它：不用重新查找，原来的地址继续有效。
            val atGuest = async(start = CoroutineStart.UNDISPATCHED) { guest.client.relays.first() }
            assertTrue(guest.client.sendRelay(hostId, message("重连")))
            assertTrue(host.client.sendRelay(guestId, message("还在")))
            assertEquals("还在", withTimeout(5_000) { atGuest.await() }.message.sessionId)
        }

    @Test
    fun ignoresFloodsOfConnectionRequests() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers()
            val host = device(crypto, brokers, config.copy(connectsPerMinute = 3))
            val guest = device(crypto, brokers)
            val hostId = host.online(listOf(first))
            guest.online(listOf(first))
            assertIs<LookupResult.Online>(guest.client.lookup(hostId))
            val atHost =
                async(start = CoroutineStart.UNDISPATCHED) {
                    host.client.relays
                        .take(4)
                        .toList()
                }
            repeat(10) { guest.client.sendRelay(hostId, connect("c$it")) }
            guest.client.sendRelay(hostId, message("其他消息不受影响"))
            assertEquals(listOf("c0", "c1", "c2", "其他消息不受影响"), withTimeout(5_000) { atHost.await() }.map { it.message.sessionId })
        }

    @Test
    fun reportsNotConnectedWithoutAnyServer() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers().apply { down += "wss://a" }
            val guest = device(crypto, brokers)
            guest.client.start(PublicSignalConfig(listOf(first), emptyList(), acceptsConnections = true))
            withTimeout(5_000) { guest.client.links.first { it["a"] == PublicLinkState.Offline } }
            assertEquals(LookupResult.NotConnected, guest.client.lookup(DeviceId.fromBody("12345678901")))
            brokers.down.clear()
            withTimeout(5_000) { guest.client.state.first { it is SignalState.Online } }
            guest.client.stop()
            assertEquals(SignalState.Idle, guest.client.state.value)
            assertNull(guest.client.deviceId.value)
            assertTrue(
                guest.client.links.value
                    .isEmpty(),
            )
        }

    @Test
    fun probingDoesNotPublishAnything() =
        cryptoTest { crypto ->
            val brokers = FakeBrokers().apply { down += "wss://b-blocked" }
            val guest = device(crypto, brokers)
            assertNotNull(guest.client.probe(second))
            brokers.down += "wss://b"
            assertNull(guest.client.probe(second))
            assertTrue(brokers.seen.isEmpty())
            assertEquals(SignalState.Idle, guest.client.state.value)
        }

    @Test
    fun rateWindowOpensAgainAfterAMinute() {
        val time = TestTimeSource()
        val window = RateWindow(limit = 2, time)
        assertEquals(listOf(true, true, false), List(3) { window.allow() })
        time += 61.seconds
        assertTrue(window.allow())
    }

    private class Device(
        val identity: IdentityKeyStore,
        val client: PublicSignalClient,
    ) {
        suspend fun online(
            servers: List<PublicMeetingServer>,
            acceptsConnections: Boolean = true,
        ): DeviceId {
            client.start(PublicSignalConfig(servers, listOf(PublicServers.stun.first()), acceptsConnections))
            return withTimeout(10_000) { assertIs<SignalState.Online>(client.state.first { it is SignalState.Online }) }.deviceId
        }
    }

    private fun CoroutineScope.device(
        crypto: CryptoProvider,
        brokers: FakeBrokers,
        settings: PublicClientConfig = config,
    ): Device {
        val identity = platformIdentityKeyStore(MemorySecrets())
        return Device(identity, PublicSignalClient(brokers, crypto, identity, this, settings))
    }

    private fun message(sessionId: String): PeerMessage = PeerMessage.Reject(sessionId, RejectReason.BUSY)

    private fun connect(sessionId: String): PeerMessage =
        PeerMessage.Connect(
            sessionId = sessionId,
            protocol = 1,
            controller = PeerIdentity(name = "主控端", platform = DevicePlatform.WEB, publicKey = "", deviceId = null),
            method = AuthMethod.PASSWORD,
            requested = emptySet(),
        )
}
