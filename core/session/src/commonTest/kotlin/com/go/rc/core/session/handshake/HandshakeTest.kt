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
import com.go.rc.core.session.handshake.HandshakeFixtures.CONTROLLER_ID
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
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
        realTimeHandshakeTest { env ->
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
        realTimeHandshakeTest { env ->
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
        realTimeHandshakeTest { env ->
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
}
