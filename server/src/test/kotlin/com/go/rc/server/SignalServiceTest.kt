package com.go.rc.server

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.SignalErrorCode
import com.go.rc.core.protocol.SignalMessage
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `/v1/signal` 的协议行为（docs/03 §5）。客户端身份用 JDK 的 Ed25519 生成，与真实客户端的签名格式一致。 */
class SignalServiceTest {
    @Test
    fun authenticationAssignsAValidDeviceId() =
        signalTest {
            var welcome: SignalMessage.Welcome? = null
            session { welcome = login(TestDevice()) }
            val received = assertNotNull(welcome)
            assertNotNull(DeviceId.parse(received.deviceId.value), "分配的设备码应通过 Luhn 校验：${received.deviceId}")
            assertEquals(25, received.heartbeatSeconds, "心跳间隔应为默认 25 秒")
        }

    @Test
    fun sameKeyKeepsTheSameDeviceIdAcrossLogins() =
        signalTest {
            val device = TestDevice()
            val first = loginOnce(device)
            val second = loginOnce(device)
            assertEquals(first, second, "同一公钥重新登录应得到同一设备码")
            val other = loginOnce(TestDevice())
            assertTrue(other != first, "不同公钥应分配不同设备码")
        }

    @Test
    fun badSignatureIsRejected() =
        signalTest {
            session {
                val failure = loginExpectingFailure(TestDevice(), corruptSignature = true)
                assertEquals(SignalErrorCode.AUTH_FAILED, failure.code, "签名被篡改应拒绝")
                assertClosed()
            }
        }

    @Test
    fun signatureForAnotherServerIsRejected() =
        signalTest {
            session {
                val failure = loginExpectingFailure(TestDevice(), hostname = "evil.example.com")
                assertEquals(SignalErrorCode.AUTH_FAILED, failure.code, "签名里的主机名与 Host 头不一致应拒绝（防转发挑战）")
            }
        }

    @Test
    fun protocolMismatchIsRejected() =
        signalTest {
            session {
                sendSignal(hello(TestDevice(), protocol = ProtocolVersion.CURRENT + 1))
                val failure = assertIs<SignalMessage.Failure>(receiveSignal())
                assertEquals(SignalErrorCode.PROTOCOL_UNSUPPORTED, failure.code, "协议主版本不同应拒绝")
                assertClosed()
            }
        }

    @Test
    fun unauthenticatedConnectionIsClosedAfterTimeout() =
        signalTest(ServerConfig(authTimeoutMillis = 300)) {
            session { assertClosed() }
        }

    @Test
    fun lookupReportsPresenceAndRegisteredKey() =
        signalTest {
            val target = TestDevice()
            session {
                val targetId = login(target).deviceId
                session {
                    login(TestDevice())
                    sendSignal(SignalMessage.Lookup("q1", targetId))
                    val online = assertIs<SignalMessage.Presence>(receiveSignal())
                    assertTrue(online.online, "目标在线时 presence 应为 online")
                    assertEquals("q1", online.requestId)
                    assertContentEquals(target.publicKey, Base64.getUrlDecoder().decode(online.publicKey), "应返回目标登记的身份公钥")

                    val stranger = DeviceId.fromBody("12345678")
                    sendSignal(SignalMessage.Lookup("q2", stranger))
                    val offline = assertIs<SignalMessage.Presence>(receiveSignal())
                    assertFalse(offline.online, "不在线的设备应为 offline")
                    assertNull(offline.publicKey, "离线时不返回公钥")
                }
            }
        }

    @Test
    fun relayIsDeliveredWithTheAuthenticatedSender() =
        signalTest {
            session {
                val targetId = login(TestDevice()).deviceId
                var senderId: DeviceId? = null
                session {
                    senderId = login(TestDevice()).deviceId
                    val forged = DeviceId.fromBody("12345678")
                    sendSignal(SignalMessage.Relay(to = targetId, from = forged, payload = "aGVsbG8"))
                }
                val delivered = assertIs<SignalMessage.Relay>(receiveSignal())
                assertEquals("aGVsbG8", delivered.payload, "负载应原样转发")
                assertEquals(senderId, delivered.from, "from 必须由服务器用已认证设备码覆盖")
                assertNull(delivered.to, "投递时不带 to")
            }
        }

    @Test
    fun relayToOfflineDeviceReportsDeviceOffline() =
        signalTest {
            session {
                login(TestDevice())
                sendSignal(SignalMessage.Relay(to = DeviceId.fromBody("12345678"), payload = "AA"))
                assertEquals(SignalErrorCode.DEVICE_OFFLINE, assertIs<SignalMessage.Failure>(receiveSignal()).code)
            }
        }

    @Test
    fun oversizedPayloadIsRejected() =
        signalTest {
            session {
                val targetId = login(TestDevice()).deviceId
                session {
                    login(TestDevice())
                    val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(SignalService.MAX_PAYLOAD_BYTES + 1))
                    sendSignal(SignalMessage.Relay(to = targetId, payload = payload))
                    assertEquals(SignalErrorCode.PAYLOAD_TOO_LARGE, assertIs<SignalMessage.Failure>(receiveSignal()).code)
                }
            }
        }

    @Test
    fun lookupsAreRateLimitedPerConnection() =
        signalTest {
            session {
                login(TestDevice())
                val stranger = DeviceId.fromBody("12345678")
                repeat(60) {
                    sendSignal(SignalMessage.Lookup("q$it", stranger))
                    assertIs<SignalMessage.Presence>(receiveSignal(), "前 60 次查询应正常返回")
                }
                sendSignal(SignalMessage.Lookup("over", stranger))
                val failure = assertIs<SignalMessage.Failure>(receiveSignal())
                assertEquals(SignalErrorCode.RATE_LIMITED, failure.code, "第 61 次查询应被限流")
                assertEquals("over", failure.requestId, "限流错误应指向被拒绝的请求")
            }
        }

    @Test
    fun relaysAreRateLimitedPerConnection() =
        signalTest {
            session {
                val targetId = login(TestDevice()).deviceId
                session {
                    login(TestDevice())
                    repeat(51) { sendSignal(SignalMessage.Relay(to = targetId, payload = "AA")) }
                    val failure = assertIs<SignalMessage.Failure>(receiveSignal())
                    assertEquals(SignalErrorCode.RATE_LIMITED, failure.code, "每秒第 51 条转发应被限流")
                }
                repeat(50) { assertIs<SignalMessage.Relay>(receiveSignal(), "前 50 条转发应送达") }
            }
        }

    @Test
    fun connectionsAreRateLimitedPerIp() =
        signalTest(ServerConfig(limits = RateLimitConfig(helloPerIpPerMinute = 3))) {
            repeat(3) { loginOnce(TestDevice()) }
            session {
                val failure = assertIs<SignalMessage.Failure>(receiveSignal())
                assertEquals(SignalErrorCode.RATE_LIMITED, failure.code, "同一 IP 每分钟第 4 次连接应被限流")
            }
        }

    @Test
    fun newSessionsTowardsOneTargetAreRateLimited() =
        signalTest(ServerConfig(limits = RateLimitConfig(helloPerIpPerMinute = 0, newSessionsPerTargetPerMinute = 2))) {
            session {
                val targetId = login(TestDevice()).deviceId
                session {
                    login(TestDevice())
                    sendSignal(SignalMessage.Relay(to = targetId, payload = "AA"))
                    sendSignal(SignalMessage.Relay(to = targetId, payload = "AA"))
                    sendSignal(SignalMessage.Ping(1))
                    assertIs<SignalMessage.Pong>(receiveSignal(), "同一来源的后续转发属于同一会话，不应计数")
                }
                session {
                    login(TestDevice())
                    sendSignal(SignalMessage.Relay(to = targetId, payload = "AA"))
                    sendSignal(SignalMessage.Ping(2))
                    assertIs<SignalMessage.Pong>(receiveSignal(), "第二个来源仍在配额内")
                }
                session {
                    login(TestDevice())
                    sendSignal(SignalMessage.Relay(to = targetId, payload = "AA"))
                    val failure = assertIs<SignalMessage.Failure>(receiveSignal())
                    assertEquals(SignalErrorCode.RATE_LIMITED, failure.code, "每分钟第 3 个新来源应被限流")
                }
            }
        }

    @Test
    fun pingIsAnsweredAndUnknownTypesAreIgnored() =
        signalTest {
            session {
                login(TestDevice())
                send(Frame.Text("""{"type":"future_feature","value":1}"""))
                sendSignal(SignalMessage.Ping(42))
                assertEquals(42, assertIs<SignalMessage.Pong>(receiveSignal(), "未知类型应被忽略，不回错误").timestamp)
            }
        }

    @Test
    fun idleConnectionIsClosed() =
        signalTest(ServerConfig(heartbeatSeconds = 1)) {
            session {
                login(TestDevice())
                assertClosed()
            }
        }

    @Test
    fun welcomeCarriesTurnCredentialsWhenConfigured() =
        signalTest(
            ServerConfig(
                turn =
                    TurnConfig(
                        secret = "s3cr3t",
                        turnUrls = listOf("turn:relay.example.com:3478"),
                        stunUrls = listOf("stun:relay.example.com:3478"),
                    ),
            ),
        ) {
            session {
                val welcome = login(TestDevice())
                val stun = welcome.iceServers.single { it.username == null }
                assertEquals(listOf("stun:relay.example.com:3478"), stun.urls)
                val turn = welcome.iceServers.single { it.username != null }
                val (expiry, id) = turn.username!!.split(':')
                assertEquals(welcome.deviceId.value, id, "TURN 用户名应为 <过期时间>:<设备码>")
                assertTrue(expiry.toLong() > System.currentTimeMillis() / 1000, "TURN 凭据应在未来过期")
                assertEquals(TurnCredentials.credentialFor("s3cr3t", turn.username!!), turn.credential)
            }
        }

    @Test
    fun turnCredentialMatchesCoturnRestApi() {
        // 期望值用 Python hmac 独立计算：base64(HMAC-SHA1("s3cr3t", "1700086400:123456782"))。
        assertEquals("UDp6UEKNbpwTJ6hAVPhQqZ8JqJQ=", TurnCredentials.credentialFor("s3cr3t", "1700086400:123456782"))
        val servers = TurnCredentials(TurnConfig(secret = "s3cr3t", turnUrls = listOf("turn:t:3478"), ttlSeconds = 86_400))
        val turn = servers.iceServers(DeviceId.fromBody("12345678"), nowMillis = 1_700_000_000_000).single()
        assertEquals("1700086400:123456782", turn.username)
        assertEquals("UDp6UEKNbpwTJ6hAVPhQqZ8JqJQ=", turn.credential)
        assertTrue(TurnCredentials(TurnConfig()).iceServers(DeviceId.fromBody("12345678"), 0).isEmpty(), "未配置时不下发任何服务器")
    }
}

// ---- 测试工具（文件级，供 SignalTestScope 共用）----

private class TestDevice {
    private val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** X.509 编码的最后 32 字节即原始公钥（RFC 8410）。 */
    val publicKey: ByteArray =
        keyPair.public.encoded
            .takeLast(32)
            .toByteArray()

    fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update(message)
            sign()
        }
}

private class SignalTestScope(
    val builder: ApplicationTestBuilder,
) {
    private val client = builder.createClient { install(WebSockets) }

    suspend fun session(block: suspend DefaultClientWebSocketSession.() -> Unit) {
        client.webSocket("/v1/signal") { block() }
    }

    suspend fun loginOnce(device: TestDevice): DeviceId {
        var id: DeviceId? = null
        session { id = login(device).deviceId }
        return id!!
    }
}

private fun signalTest(
    config: ServerConfig = ServerConfig(),
    block: suspend SignalTestScope.() -> Unit,
) = testApplication {
    application { gorcModule(config) }
    SignalTestScope(this).block()
}

private fun hello(
    device: TestDevice,
    protocol: Int = ProtocolVersion.CURRENT,
) = SignalMessage.Hello(
    protocol = protocol,
    publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(device.publicKey),
    platform = DevicePlatform.MACOS,
    appVersion = "0.1.0",
)

private suspend fun DefaultClientWebSocketSession.login(
    device: TestDevice,
    hostname: String = "localhost",
): SignalMessage.Welcome {
    authenticate(device, hostname, corruptSignature = false)
    return assertIs<SignalMessage.Welcome>(receiveSignal(), "认证成功后应收到 welcome")
}

private suspend fun DefaultClientWebSocketSession.loginExpectingFailure(
    device: TestDevice,
    hostname: String = "localhost",
    corruptSignature: Boolean = false,
): SignalMessage.Failure {
    authenticate(device, hostname, corruptSignature)
    return assertIs<SignalMessage.Failure>(receiveSignal(), "认证失败应收到 error")
}

private suspend fun DefaultClientWebSocketSession.authenticate(
    device: TestDevice,
    hostname: String,
    corruptSignature: Boolean,
) {
    sendSignal(hello(device))
    val challenge = assertIs<SignalMessage.Challenge>(receiveSignal(), "hello 之后应收到 challenge")
    val nonce = Base64.getUrlDecoder().decode(challenge.nonce)
    assertEquals(32, nonce.size, "nonce 应为 32 字节")
    val signature = device.sign(SignalAuth.signedMessage(hostname, nonce, device.publicKey))
    if (corruptSignature) signature[0] = (signature[0].toInt() xor 1).toByte()
    sendSignal(SignalMessage.Auth(Base64.getUrlEncoder().withoutPadding().encodeToString(signature)))
}

private suspend fun DefaultClientWebSocketSession.sendSignal(message: SignalMessage) {
    send(Frame.Text(ProtocolJson.encodeToString(SignalMessage.serializer(), message)))
}

private suspend fun DefaultClientWebSocketSession.receiveSignal(): SignalMessage =
    withTimeout(5_000) {
        var message: SignalMessage? = null
        while (message == null) {
            val frame = incoming.receive()
            if (frame is Frame.Text) message = ProtocolJson.decodeFromString(SignalMessage.serializer(), frame.readText())
        }
        message
    }

/** 服务器应在超时内关闭连接（收到关闭帧或通道结束）。 */
private suspend fun DefaultClientWebSocketSession.assertClosed() {
    withTimeout(5_000) {
        while (true) {
            val result = incoming.receiveCatching()
            if (result.isClosed || result.getOrNull() is Frame.Close) break
        }
    }
}
