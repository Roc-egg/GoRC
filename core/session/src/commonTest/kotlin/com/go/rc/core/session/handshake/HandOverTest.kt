package com.go.rc.core.session.handshake

import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 被控端把用户接受了的会话交给另一个进程（iOS 27 以下的广播扩展，ADR-032）。 */
class HandOverTest {
    private val requested = SessionPermission.ATTENDED_DEFAULT

    @Test
    fun acceptedConnectionIsToldWhereToReconnect() =
        realTimeHandshakeTest { env ->
            env.handingOver.start()
            var accepted: Pair<VerifiedPeer, Approval>? = null
            env.handOver = { peer, approval ->
                accepted = peer to approval
                50123
            }
            val outcome = assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD, requested))
            assertEquals(50123, outcome.movedTo)
            // 旧版本主控端只看得到原因，应当是“对方正忙”而不是“拒绝”。
            assertEquals(RejectReason.BUSY, outcome.rejectReason)
            val (peer, approval) = checkNotNull(accepted)
            assertContentEquals(env.controllerKey, peer.publicKey, "交接的是已经证明过身份的那台设备")
            assertTrue(SessionPermission.CONTROL_INPUT !in approval.permissions, "iOS 不接受操作")
            assertNull(env.handingOver.activeSession.value, "会话不在这个进程里")
        }

    @Test
    fun nothingIsHandedOverWithoutPasswordOrConsent() =
        realTimeHandshakeTest { env ->
            env.handingOver.start()
            env.handOver = { _, _ -> error("没有通过认证与确认就不能交接") }
            val wrong = assertIs<HandshakeOutcome.Failed>(env.connect("wrongpwd", requested))
            assertEquals(RejectReason.BAD_PASSWORD, wrong.rejectReason)
            env.answer = { null }
            val declined = assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD, requested))
            assertEquals(RejectReason.USER_DECLINED, declined.rejectReason)
            assertNull(declined.movedTo)
        }

    @Test
    fun cancellingTheSystemDialogCountsAsDeclined() =
        realTimeHandshakeTest { env ->
            env.handingOver.start()
            env.handOver = { _, _ -> null }
            val outcome = assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD, requested))
            assertEquals(RejectReason.USER_DECLINED, outcome.rejectReason)
            assertNull(outcome.movedTo)
        }
}
