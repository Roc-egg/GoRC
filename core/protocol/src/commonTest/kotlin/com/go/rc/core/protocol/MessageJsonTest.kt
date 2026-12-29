package com.go.rc.core.protocol

import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MessageJsonTest {
    private val device = DeviceId.fromBody("12345678")

    @Test
    fun signalMessagesUseTypeDiscriminatorAndRoundTrip() {
        val messages =
            listOf<SignalMessage>(
                SignalMessage.Hello(ProtocolVersion.CURRENT, "pk", DevicePlatform.WINDOWS, "0.1.0"),
                SignalMessage.Welcome(
                    device,
                    listOf(IceServerConfig(listOf("turn:turn.example.com:3478"), "1700000000:abc", "secret")),
                    heartbeatSeconds = 25,
                ),
                SignalMessage.Relay(to = device, payload = "AAEC"),
                SignalMessage.Failure(SignalErrorCode.DEVICE_OFFLINE, "offline", requestId = "r1"),
            )
        for (message in messages) {
            val text = ProtocolJson.encodeToString(SignalMessage.serializer(), message)
            assertEquals(message, ProtocolJson.decodeFromString(SignalMessage.serializer(), text))
        }
        val hello = ProtocolJson.encodeToString(SignalMessage.serializer(), messages.first())
        assertEquals(
            "hello",
            Json
                .parseToJsonElement(hello)
                .jsonObject["type"]
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun unknownFieldsFromNewerPeersAreIgnored() {
        val text = """{"type":"ping","timestamp":5,"futureField":{"a":1}}"""
        assertEquals(SignalMessage.Ping(5), ProtocolJson.decodeFromString(SignalMessage.serializer(), text))
    }

    @Test
    fun peerHandshakeRoundTrips() {
        val identity = PeerIdentity(device, "pk", "办公室电脑", DevicePlatform.MACOS)
        val messages =
            listOf<PeerMessage>(
                PeerMessage.Connect("s1", 1, identity, AuthMethod.PASSWORD, SessionPermission.ATTENDED_DEFAULT),
                PeerMessage.PakeParams("s1", "salt", KdfParams(memoryKiB = 19456, iterations = 2, parallelism = 1)),
                PeerMessage.Reject("s1", RejectReason.LOCKED_OUT, retryAfterSeconds = 60),
                PeerMessage.Sealed("s1", seq = 3, ciphertext = "xyz"),
                PeerMessage.Connect("s1", 1, identity, AuthMethod.TRUSTED_DEVICE, SessionPermission.ATTENDED_DEFAULT, ephemeral = "eC"),
                PeerMessage.TrustReply("s1", identity, ephemeral = "eS", signature = "sig"),
                PeerMessage.TrustConfirm("s1", signature = "sig"),
            )
        for (message in messages) {
            val text = ProtocolJson.encodeToString(PeerMessage.serializer(), message)
            assertEquals(message, ProtocolJson.decodeFromString(PeerMessage.serializer(), text))
        }
    }

    @Test
    fun sealedBodiesRoundTrip() {
        val bodies =
            listOf<SealedBody>(
                SealedBody.IdentityProof("sig"),
                SealedBody.Accepted(SessionPermission.ATTENDED_DEFAULT),
                SealedBody.Offer("v=0"),
                SealedBody.Offer("v=0", generation = 2, direct = true),
                SealedBody.Candidate("candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host", "0"),
                SealedBody.Bye("hangup"),
            )
        for (body in bodies) {
            val text = ProtocolJson.encodeToString(SealedBody.serializer(), body)
            assertEquals(body, ProtocolJson.decodeFromString(SealedBody.serializer(), text))
        }
        assertEquals(
            """{"type":"identity-proof","signature":"sig"}""",
            ProtocolJson.encodeToString(SealedBody.serializer(), bodies.first()),
        )
    }

    /** 信任设备（docs/03 §6.4）只追加字段：旧版本发来的消息没有它们时按“没有信任”处理，口令连接也不带多余的字段。 */
    @Test
    fun trustFieldsAreOptional() {
        assertEquals(
            SealedBody.Accepted(setOf(SessionPermission.VIEW_SCREEN), trusted = false),
            ProtocolJson.decodeFromString(SealedBody.serializer(), """{"type":"accepted","granted":["view"]}"""),
        )
        val identity = PeerIdentity(device, "pk", "办公室电脑", DevicePlatform.MACOS)
        val connect = PeerMessage.Connect("s1", 1, identity, AuthMethod.PASSWORD, setOf(SessionPermission.VIEW_SCREEN))
        val json = Json.parseToJsonElement(ProtocolJson.encodeToString(PeerMessage.serializer(), connect)).jsonObject
        assertEquals(false, "ephemeral" in json)
        assertEquals("password", json["method"]?.jsonPrimitive?.content)
    }

    /** 走中继时试直连（ADR-033）只追加字段：旧版本的 caps 没有声明就不去试，没有标明的 offer 照旧是首次连接或断线重连。 */
    @Test
    fun directLinkFieldsAreOptional() {
        val caps = ProtocolJson.decodeFromString(ControlMessage.serializer(), """{"type":"caps","platform":"windows"}""")
        assertEquals(ControlMessage.Capabilities(DevicePlatform.WINDOWS, switchesLink = false), caps)
        assertEquals(
            SealedBody.Offer("v=0", generation = 1, direct = false),
            ProtocolJson.decodeFromString(SealedBody.serializer(), """{"type":"offer","sdp":"v=0","generation":1}"""),
        )
        assertEquals(
            """{"type":"switch-link"}""",
            ProtocolJson.encodeToString(ControlMessage.serializer(), ControlMessage.SwitchLink),
        )
    }

    /**
     * 平台是必填的固定取值：新平台只能追加，而且旧版本收到不认识的取值会解析失败、丢弃整条消息（ADR-036）。
     * 所以 Linux 设备要求信令服务端与对方都已更新。
     */
    @Test
    fun platformNamesAreStableAndUnknownOnesAreRejected() {
        val names = DevicePlatform.entries.map { ProtocolJson.encodeToString(DevicePlatform.serializer(), it).trim('"') }
        assertEquals(listOf("android", "ios", "harmonyos", "windows", "macos", "web", "linux"), names)
        assertFailsWith<SerializationException> {
            ProtocolJson.decodeFromString(ControlMessage.serializer(), """{"type":"caps","platform":"haiku"}""")
        }
    }

    @Test
    fun controlMessagesUseStableWireNames() {
        val text =
            ProtocolJson.encodeToString(
                ControlMessage.serializer(),
                ControlMessage.SetQuality(QualityMode.ORIGINAL, maxFps = 0, codec = CodecPreference.AUTO),
            )
        assertEquals("""{"type":"quality","mode":"original","maxFps":0,"codec":"auto"}""", text)
        assertEquals(
            """{"type":"capture-state","state":"permission-required"}""",
            ProtocolJson.encodeToString(ControlMessage.serializer(), ControlMessage.CaptureState(CaptureStateKind.PERMISSION_REQUIRED)),
        )
    }

    @Test
    fun dataChannelStreamIdsAreUnique() {
        val ids = DataChannelSpec.entries.map { it.streamId }
        assertEquals(ids.size, ids.toSet().size)
    }

    /** 只有帧率是必有的：旧系统说不出编码器、主控端不回反馈时没有带宽。 */
    @Test
    fun streamStatsKeepsOptionalFieldsOptional() {
        val full =
            ControlMessage.StreamStats(
                5,
                encodeMicros = 4100,
                hardware = true,
                encoder = "NVENC",
                availableKbps = 80_000,
                lossPermille = 2,
            )
        assertEquals(
            """{"type":"stream-stats","encodedFps":5,"encodeMicros":4100,"hardware":true,"encoder":"NVENC","availableKbps":80000,"lossPermille":2}""",
            ProtocolJson.encodeToString(ControlMessage.serializer(), full),
        )
        val bare = ProtocolJson.decodeFromString(ControlMessage.serializer(), """{"type":"stream-stats","encodedFps":0,"later":1}""")
        assertEquals(ControlMessage.StreamStats(0), bare)
    }

    @Test
    fun inputStateNames() {
        val names = listOf("none", "elevated-window", "secure-desktop", "unresponsive")
        assertEquals(
            names.map { """{"type":"input-state","obstacle":"$it"}""" },
            InputObstacle.entries.map { ProtocolJson.encodeToString(ControlMessage.serializer(), ControlMessage.InputState(it)) },
        )
    }
}
