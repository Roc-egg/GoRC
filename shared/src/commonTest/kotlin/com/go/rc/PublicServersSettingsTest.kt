package com.go.rc

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.signal.PublicServers
import com.go.rc.ui.home.RemoteDraft
import com.go.rc.ui.home.publicMismatch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 公共服务器、自建中继怎么从设置落到连接上（ADR-040）。 */
class PublicServersSettingsTest {
    @Test
    fun nothingIsContactedUntilTheUserSelectsAServer() {
        val fresh = AppSettings()
        assertTrue(fresh.publicMeeting.isEmpty() && fresh.publicStun.isEmpty())
        assertFalse(fresh.usesPublicServers)

        val chosen = fresh.toggleMeeting("emqx")
        assertTrue(chosen.usesPublicServers)
        assertEquals(PublicServers.suggestedStun, chosen.publicStun, "没有 STUN 几乎连不上，第一次替用户选好")
        assertFalse(chosen.toggleMeeting("emqx").usesPublicServers)

        val ownStun = fresh.toggleStun("google").toggleMeeting("emqx")
        assertEquals(setOf("google"), ownStun.publicStun, "用户自己选过的不改")
        val noStun = chosen.copy(publicStun = emptySet()).toggleMeeting("hivemq")
        assertTrue(noStun.publicStun.isEmpty(), "特意去掉的不再加回来")
    }

    @Test
    fun ownServerAndLanOnlyTakePrecedence() {
        val chosen = AppSettings().toggleMeeting("emqx")
        assertFalse(chosen.copy(signalServer = "wss://signal.example.com").usesPublicServers)
        assertFalse(chosen.copy(lanOnly = true).usesPublicServers)
        assertFalse(chosen.copy(publicMeeting = setOf("以后去掉了的")).usesPublicServers)
    }

    @Test
    fun explainsWhenTheOtherDeviceUsesAServerWeDoNot() {
        val draft = RemoteDraft(text = "305 399 209 140", publicServers = setOf("hivemq", "mosquitto"))
        var used: String? = null
        val mismatch = assertNotNull(publicMismatch(draft, AppSettings().toggleMeeting("emqx")) { used = it })
        assertEquals("HiveMQ", mismatch.name)
        assertNotNull(mismatch.onUse).invoke()
        assertEquals("hivemq", used)

        assertNull(publicMismatch(draft, AppSettings().toggleMeeting("mosquitto")) {}, "有一个相同就行")
        assertNull(publicMismatch(draft, AppSettings(lanOnly = true)) {})
        assertNull(publicMismatch(RemoteDraft(text = "305 399 209 140"), AppSettings()) {}, "对方没有写明就不猜")
        assertNull(assertNotNull(publicMismatch(draft, AppSettings(signalServer = "wss://a.b")) {}).onUse, "用着自己的服务器时只说明")
    }

    @Test
    fun readsRelayAddressesTheWayPeopleTypeThem() {
        val mac = DevicePlatform.MACOS
        assertEquals(RelayAddress.None, parseRelayAddress("  ", mac))
        assertEquals(RelayAddress.Valid("turn:relay.example.com:3478"), parseRelayAddress("turn:relay.example.com:3478", mac))
        assertEquals(RelayAddress.Valid("turn:relay.example.com"), parseRelayAddress(" relay.example.com ", mac))
        assertEquals(RelayAddress.Valid("turn:192.0.2.1:3478?transport=udp"), parseRelayAddress("TURN:192.0.2.1:3478?transport=UDP", mac))
        assertEquals(RelayAddress.Valid("turn:[2001:db8::1]:3478"), parseRelayAddress("turn:[2001:db8::1]:3478", mac))
        for (bad in listOf(
            "turn:",
            "http://relay.example.com",
            "turn:a b",
            "relay.example.com:99999",
            "relay.example.com:0",
            "turn:user@host",
            "-a.b",
        )) {
            assertEquals(RelayAddress.Malformed, parseRelayAddress(bad, mac), bad)
        }
        for (tls in listOf("turns:relay.example.com:443", "turn:relay.example.com:3478?transport=tcp")) {
            assertEquals(RelayAddress.Unsupported, parseRelayAddress(tls, mac), "原生端只支持 UDP 中继")
            assertEquals(RelayAddress.Valid(tls), parseRelayAddress(tls, DevicePlatform.WEB))
        }
    }

    @Test
    fun ownRelayReplacesTheOneFromTheServer() {
        val given =
            listOf(
                IceServerConfig(listOf("stun:s.example.com", "turn:s.example.com"), "u", "c"),
                IceServerConfig(listOf("turns:s.example.com")),
            )
        assertEquals(given, given.withOwnRelay(null))
        val settings = AppSettings(relayServer = "mine.example.com", relayUsername = "me", relayCredential = "secret")
        val own = assertNotNull(settings.ownRelay(DevicePlatform.MACOS))
        assertEquals(IceServerConfig(listOf("turn:mine.example.com"), "me", "secret"), own)
        assertEquals(listOf(IceServerConfig(listOf("stun:s.example.com"), "u", "c"), own), given.withOwnRelay(own))
        assertEquals(listOf(own), emptyList<IceServerConfig>().withOwnRelay(own), "没有服务器时也能只用自己的中继")
        assertNull(settings.copy(lanOnly = true).ownRelay(DevicePlatform.MACOS), "仅局域网时不连任何服务器")
        assertNull(settings.copy(relayServer = "http://x").ownRelay(DevicePlatform.MACOS))
    }

    /** 原生端每次随机用一个 STUN：只留下测出来最快的。 */
    @Test
    fun keepsOnlyTheFastestStunServer() =
        runTest {
            val times = mutableMapOf<String, Long?>("stun:a" to 90L, "stun:b" to null, "stun:c" to 30L)
            val selector = StunSelector { times[it] }
            val servers = times.keys.map { IceServerConfig(listOf(it)) } + IceServerConfig(listOf("turn:t"), "u", "c")
            assertEquals(servers, selector.prefer(servers), "还没有测过")
            selector.refresh(servers.stunUrls())
            assertEquals(listOf(IceServerConfig(listOf("stun:c")), servers.last()), selector.prefer(servers))
            times.keys.forEach { times[it] = null }
            selector.refresh(servers.stunUrls())
            assertEquals(servers, selector.prefer(servers), "一个都不通时不要全去掉")
            assertEquals(servers.take(1), selector.prefer(servers.take(1)))
        }
}
