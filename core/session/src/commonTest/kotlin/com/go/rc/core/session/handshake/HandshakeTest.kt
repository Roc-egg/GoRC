package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.session.CloseReason
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 两端握手在内存管道上的关键路径：成功建立会话并互发 Sealed 消息、密码错误被拒（且不弹确认窗口）、篡改的 Sealed 消息被拒。
 * 用真实的原生原语；没有原生引擎的环境跳过。真实时间运行（握手里有阻塞的原生调用与超时）。
 */
class HandshakeTest {
    @Test
    fun correctPasswordEstablishesSessionOnBothSides() =
        realTimeTest { env ->
            val outcome = env.connect(PASSWORD)
            val session = assertIs<HandshakeOutcome.Established>(outcome).session
            assertEquals(1, env.approvals.size, "认证通过后应弹出一次确认窗口")
            val request = env.approvals.single()
            assertEquals(CONTROLLER_ID, request.peerDeviceId)
            assertEquals(session.safetyNumber, request.safetyNumber, "两端的安全码应一致")
            assertEquals(setOf(SessionPermission.VIEW_SCREEN, SessionPermission.CONTROL_INPUT), session.granted)

            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            assertEquals(SessionRole.CONTROLLED, controlled.role)
            assertTrue(controlled.peer.publicKey.contentEquals(env.controllerKey))
            assertTrue(session.peer.publicKey.contentEquals(env.controlledKey))

            assertTrue(session.send(SealedBody.Offer("v=0 test")))
            assertEquals(SealedBody.Offer("v=0 test"), withTimeout(5_000) { controlled.incoming.first() })
            assertTrue(controlled.send(SealedBody.Answer("v=0 answer")))
            assertEquals(SealedBody.Answer("v=0 answer"), withTimeout(5_000) { session.incoming.first() })

            session.close()
            assertEquals(CloseReason.LOCAL_HANGUP, session.ended.value)
            assertEquals(CloseReason.REMOTE_HANGUP, withTimeout(5_000) { controlled.ended.first { it != null } })
            withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }
        }

    @Test
    fun wrongPasswordIsRejectedWithoutPrompt() =
        realTimeTest { env ->
            val outcome = assertIs<HandshakeOutcome.Failed>(env.connect("wrongpw2"))
            assertEquals(CloseReason.REJECTED, outcome.reason)
            assertEquals(RejectReason.BAD_PASSWORD, outcome.rejectReason)
            assertTrue(env.approvals.isEmpty(), "认证失败时不得弹出确认窗口")
            assertEquals(null, env.endpoint.activeSession.value)
            // 被控端应已释放“忙”状态：随后用正确密码可以连上。
            assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD))
        }

    @Test
    fun tamperedSealedMessageIsRejected() =
        realTimeTest { env ->
            // 握手阶段：篡改主控端发出的第一条 Sealed（identity-proof），被控端必须拒绝且不弹窗。
            env.tamperNextSealed = true
            val outcome = assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD))
            assertEquals(CloseReason.REJECTED, outcome.reason)
            assertTrue(env.approvals.isEmpty())

            // 会话阶段：篡改一条 offer，被控端按安全违规结束会话。
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            env.tamperNextSealed = true
            session.send(SealedBody.Offer("v=0 tampered"))
            assertEquals(CloseReason.SECURITY_VIOLATION, withTimeout(5_000) { controlled.ended.first { it != null } })
            session.close()
        }

    private class Env(
        val crypto: CryptoProvider,
        val scope: CoroutineScope,
        controllerIdentity: IdentityKeyStore,
        controlledIdentity: IdentityKeyStore,
        val controllerKey: ByteArray,
        val controlledKey: ByteArray,
    ) {
        val approvals = mutableListOf<ApprovalRequest>()
        var tamperNextSealed = false
        private val toController = MutableSharedFlow<PeerEnvelope>(extraBufferCapacity = 64)
        private val toControlled = MutableSharedFlow<PeerEnvelope>(extraBufferCapacity = 64)

        private val controllerHub = PeerHub(MemoryTransport(CONTROLLER_ID, toController) { to, message -> deliver(to, message) }, scope)
        private val controlledHub = PeerHub(MemoryTransport(CONTROLLED_ID, toControlled) { to, message -> deliver(to, message) }, scope)
        private val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())

        val endpoint =
            ControlledEndpoint(
                hub = controlledHub,
                crypto = crypto,
                local = LocalDevice(controlledIdentity, "被控端", DevicePlatform.MACOS) { CONTROLLED_ID },
                scope = scope,
                passwordVerifier = { record },
                approval = { request ->
                    approvals += request
                    request.requested
                },
            )

        private val controller =
            ControllerHandshake(
                hub = controllerHub,
                crypto = crypto,
                local = LocalDevice(controllerIdentity, "主控端", DevicePlatform.WINDOWS) { CONTROLLER_ID },
                scope = scope,
            )

        /** 被控端在上一次握手失败后释放“忙”状态是异步的：遇到 busy 稍等重试。 */
        suspend fun connect(password: String): HandshakeOutcome {
            repeat(BUSY_RETRIES) {
                val outcome = controller.connect(CONTROLLED_ID, controlledKey, password, setOf(SessionPermission.CONTROL_INPUT))
                if (outcome !is HandshakeOutcome.Failed || outcome.rejectReason != RejectReason.BUSY) return outcome
                delay(BUSY_RETRY_DELAY_MILLIS)
            }
            error("被控端一直处于忙状态")
        }

        private suspend fun deliver(
            from: DeviceId,
            message: PeerMessage,
        ) {
            val delivered =
                if (from == CONTROLLER_ID && message is PeerMessage.Sealed && tamperNextSealed) {
                    tamperNextSealed = false
                    message.copy(ciphertext = flipFirstChar(message.ciphertext))
                } else {
                    message
                }
            val target = if (from == CONTROLLER_ID) toControlled else toController
            target.emit(PeerEnvelope(from, delivered))
        }

        private fun flipFirstChar(text: String): String = (if (text[0] == 'A') 'B' else 'A') + text.substring(1)
    }

    private class MemoryTransport(
        private val self: DeviceId,
        override val incoming: Flow<PeerEnvelope>,
        private val route: suspend (DeviceId, PeerMessage) -> Unit,
    ) : PeerTransport {
        override suspend fun send(
            to: DeviceId,
            message: PeerMessage,
        ): Boolean {
            route(self, message)
            return true
        }
    }

    private class MemorySecretStore : SecretStore {
        private val values = mutableMapOf<String, ByteArray>()

        override suspend fun get(name: String): ByteArray? = values[name]?.copyOf()

        override suspend fun put(
            name: String,
            value: ByteArray,
        ) {
            values[name] = value.copyOf()
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    private fun realTimeTest(body: suspend (Env) -> Unit) =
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
                try {
                    // 身份私钥存在内存替身里，不碰钥匙串中的真实条目。
                    val controllerIdentity = platformIdentityKeyStore(MemorySecretStore())
                    val controlledIdentity = platformIdentityKeyStore(MemorySecretStore())
                    val env =
                        Env(
                            crypto,
                            scope,
                            controllerIdentity,
                            controlledIdentity,
                            controllerIdentity.publicKey(),
                            controlledIdentity.publicKey(),
                        )
                    env.endpoint.start()
                    body(env)
                } finally {
                    scope.cancel()
                }
            }
        }

    private companion object {
        const val PASSWORD = "k7m2p9qx"
        val CONTROLLER_ID = DeviceId.fromBody("12345678")
        val CONTROLLED_ID = DeviceId.fromBody("87654321")
        const val BUSY_RETRIES = 50
        const val BUSY_RETRY_DELAY_MILLIS = 20L
    }
}
