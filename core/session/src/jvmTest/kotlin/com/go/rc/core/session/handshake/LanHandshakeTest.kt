package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.ktorSignalTransport
import com.go.rc.core.signal.platformLanNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 不经任何服务器的局域网直连（docs/03 §10、ADR-024）：被控端在回环地址上监听 `/v1/lan`，主控端连上后读出 `lan-hello`，
 * 在同一条 WebSocket 上完成与经服务器时相同的 SPAKE2+ 握手。没有原生引擎（密码学原语）时跳过。
 */
class LanHandshakeTest {
    @Test
    fun controllerConnectsOverLanWithoutServer() =
        runTest {
            val crypto =
                try {
                    platformCryptoProvider()
                } catch (e: Exception) {
                    println("跳过：当前环境没有可用的密码学原语（${e::class.simpleName}）")
                    return@runTest
                }
            withContext(Dispatchers.Default) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val network = assertNotNull(platformLanNetwork())
                val client = ktorSignalTransport()
                try {
                    val controlledIdentity = platformIdentityKeyStore(MemorySecretStore())
                    val controllerIdentity = platformIdentityKeyStore(MemorySecretStore())
                    val controlledKey = controlledIdentity.publicKey()

                    // 被控端：局域网传输 + 与服务器路径共用的 ControlledEndpoint；没有设备码（仅局域网模式）。
                    val controlledLan =
                        LanPeerTransport(
                            client = null,
                            hello = {
                                LanMessage.Hello(
                                    ProtocolVersion.CURRENT,
                                    Base64Url.encode(controlledKey),
                                    "被控端",
                                    DevicePlatform.MACOS,
                                )
                            },
                            scope = scope,
                        )
                    val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())
                    val approvals = Collections.synchronizedList(mutableListOf<ApprovalRequest>())
                    val endpoint =
                        ControlledEndpoint(
                            hub = PeerHub(MultiPeerTransport(relay = null, lan = controlledLan), scope),
                            crypto = crypto,
                            local = LocalDevice(controlledIdentity, "被控端", DevicePlatform.MACOS) { null },
                            scope = scope,
                            passwordVerifier = { record },
                            approval = { request ->
                                approvals += request
                                Approval(request.requested)
                            },
                        )
                    endpoint.start()
                    val port = assertNotNull(network.startServer(0) { controlledLan.accept(it) })

                    // 主控端。
                    val controllerLan = LanPeerTransport(client, hello = { null }, scope = scope)
                    val controller =
                        ControllerHandshake(
                            PeerHub(MultiPeerTransport(relay = null, lan = controllerLan), scope),
                            crypto,
                            LocalDevice(controllerIdentity, "主控端", DevicePlatform.WINDOWS) { null },
                            scope,
                        )
                    val target = LanAddress("127.0.0.1", port)

                    // 密码错误：与经服务器时一样被拒绝。
                    val first = assertIs<LanOpenResult.Opened>(controllerLan.open(target))
                    val wrong = controller.connect(first.address, controlledKey, "wrongpw2", setOf(SessionPermission.CONTROL_INPUT))
                    assertEquals(RejectReason.BAD_PASSWORD, assertIs<HandshakeOutcome.Failed>(wrong).rejectReason)
                    controllerLan.close(first.address)

                    // 密码正确：建立加密会话；局域网对端没有经服务器认证的设备码，确认窗口拿到的是局域网地址。
                    val opened = assertIs<LanOpenResult.Opened>(controllerLan.open(target))
                    assertContentEquals(controlledKey, Base64Url.decode(opened.hello.publicKey))
                    assertEquals("被控端", opened.hello.name)
                    val outcome = controller.connect(opened.address, controlledKey, PASSWORD, setOf(SessionPermission.CONTROL_INPUT))
                    val session = assertIs<HandshakeOutcome.Established>(outcome).session
                    assertNull(session.peer.deviceId)
                    val request = approvals.last()
                    assertEquals("127.0.0.1", assertIs<PeerAddress.Lan>(request.peer).host)
                    val controlled = withTimeout(5_000) { endpoint.activeSession.first { it != null } }!!
                    assertEquals(session.safetyNumber, controlled.safetyNumber)

                    // 会话消息走同一条连接：主控端断开，被控端收到 bye。
                    session.close()
                    assertEquals(CloseReason.REMOTE_HANGUP, withTimeout(5_000) { controlled.ended.first { it != null } })
                    controllerLan.close(opened.address)

                    // 没有人监听的端口：连不上。
                    network.stopServer()
                    assertIs<LanOpenResult.Unreachable>(controllerLan.open(target))
                } finally {
                    client.close()
                    network.close()
                    scope.cancel()
                }
            }
        }
}
