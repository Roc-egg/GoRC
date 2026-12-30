package com.go.rc.core.session.handshake

import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.SessionPermission.CLIPBOARD
import com.go.rc.core.model.SessionPermission.CONTROL_INPUT
import com.go.rc.core.model.SessionPermission.FILE_TRANSFER
import com.go.rc.core.model.SessionPermission.VIEW_SCREEN
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.protocol.SealedBody
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 信任设备（docs/03 §6.4、§8）：建立信任、免密连接、按设置跳过确认，以及冒充与取消信任。 */
class TrustedDeviceTest {
    private val requested = SessionPermission.ATTENDED_DEFAULT

    @Test
    fun trustedDeviceConnectsWithoutPassword() =
        realTimeHandshakeTest { env ->
            val refused = assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested))
            assertEquals(RejectReason.NOT_TRUSTED, refused.rejectReason, "没有信任过的设备不能免密连接")
            assertTrue(env.approvals.isEmpty(), "没有信任时不得弹出确认窗口")

            env.answer = { Approval(it.requested, trustDevice = true) }
            env.connect(PASSWORD, requested).endSession(env, expectTrusted = true)
            assertTrue(env.approvals.single().canTrust)

            // 默认仍要确认，只是不再需要密码；已经信任的设备不再显示“信任此设备”。
            val session = env.connect(password = null, requested).established(expectTrusted = true)
            assertEquals(2, env.approvals.size)
            assertFalse(env.approvals.last().canTrust)
            assertEquals(requested, session.granted)
            // 会话密钥两端一致，消息能互通。
            val controlled = withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }!!
            assertTrue(session.send(SealedBody.Offer("v=0 trusted")))
            assertEquals(SealedBody.Offer("v=0 trusted"), withTimeout(5_000) { controlled.incoming.first() })
            session.close()
        }

    /** 关闭“被控时需要我确认”后，用密码连接也不弹窗；密码仍必须正确，也不会因此信任对方。 */
    @Test
    fun passwordConnectionSkipsApprovalWhenTurnedOff() =
        realTimeHandshakeTest { env ->
            env.skipApproval = true
            env.answer = { error("关闭确认后不应弹出确认窗口") }
            val session = env.connect(PASSWORD, requested).established(expectTrusted = false)
            assertEquals(requested, session.granted)
            session.close()
            withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }

            val wrong = assertIs<HandshakeOutcome.Failed>(env.connect("wrongpwd", requested))
            assertEquals(RejectReason.BAD_PASSWORD, wrong.rejectReason)
            val untrusted = assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested))
            assertEquals(RejectReason.NOT_TRUSTED, untrusted.rejectReason, "没有问过用户，不能因为密码对就信任对方")

            env.skipApproval = false
            env.answer = { Approval(it.requested) }
            env.connect(PASSWORD, requested).endSession(env, expectTrusted = false)
            assertEquals(1, env.approvals.size, "重新打开后立即恢复确认")
        }

    /** 不弹窗时，用户当面拒绝过的权限仍不授予，也不改动记住的授权范围。 */
    @Test
    fun declinedPermissionsStayDeclinedWithoutApproval() =
        realTimeHandshakeTest { env ->
            env.answer = { Approval(it.requested - CLIPBOARD, trustDevice = true) }
            env.connect(PASSWORD, setOf(VIEW_SCREEN, CLIPBOARD)).endSession(env, expectTrusted = true)
            val remembered =
                env.trust.grants.values
                    .single()

            env.skipApproval = true
            for (password in listOf(null, PASSWORD)) {
                val session = env.connect(password, requested).established(expectTrusted = true)
                assertEquals(requested - CLIPBOARD, session.granted)
                session.close()
                withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }
            }
            assertEquals(1, env.approvals.size)
            assertEquals(
                remembered,
                env.trust.grants.values
                    .single(),
            )
        }

    /** 本机还不能读写文件的平台：对方申请了也不出现在确认窗口里，更不会给出去。 */
    @Test
    fun filesAreNotOfferedWhereTheyAreUnsupported() =
        realTimeHandshakeTest { env ->
            env.filesSupported = false
            env.skipApproval = true
            val session = env.connect(PASSWORD, requested).established(expectTrusted = false)
            assertEquals(requested - FILE_TRANSFER, session.granted)
            session.close()
        }

    /** 只传文件（ADR-042）：看不到屏幕，也不能夹带别的权限；本机不支持文件时直接拒绝，不弹没有内容的确认窗口。 */
    @Test
    fun aFileSessionHasNothingButFiles() =
        realTimeHandshakeTest { env ->
            val session = env.connect(PASSWORD, setOf(FILE_TRANSFER, CLIPBOARD)).established(expectTrusted = false)
            assertEquals(setOf(FILE_TRANSFER), session.granted)
            assertEquals(setOf(FILE_TRANSFER), env.approvals.single().requested)
            session.close()
            withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }

            env.answer = { Approval(emptySet()) }
            assertEquals(
                RejectReason.USER_DECLINED,
                assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD, setOf(FILE_TRANSFER))).rejectReason,
            )
            env.filesSupported = false
            assertEquals(
                RejectReason.NOT_ALLOWED,
                assertIs<HandshakeOutcome.Failed>(env.connect(PASSWORD, setOf(FILE_TRANSFER))).rejectReason,
            )
            assertEquals(2, env.approvals.size)
        }

    /** 知道双方公钥、但没有主控端私钥的人冒充信任的设备：不能连上，也不能让本机弹窗。 */
    @Test
    fun impersonatingATrustedControllerFails() =
        realTimeHandshakeTest { env ->
            env.skipApproval = true
            env.trust.grants[env.controllerKey.toList()] = TrustGrant(requested, requested)
            env.rewrite = { if (it is PeerMessage.TrustConfirm) it.copy(signature = "A".repeat(86)) else it }
            assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested))
            assertTrue(env.approvals.isEmpty())
            assertEquals(null, env.endpoint.activeSession.value)
        }

    /** 冒充被控端，或中间人换掉临时公钥：主控端验签失败，按安全违规中止。 */
    @Test
    fun impersonatingTheControlledDeviceFails() =
        realTimeHandshakeTest { env ->
            env.trust.grants[env.controllerKey.toList()] = TrustGrant(requested, requested)
            env.rewrite = { if (it is PeerMessage.TrustReply) it.copy(signature = "A".repeat(86)) else it }
            assertEquals(CloseReason.SECURITY_VIOLATION, assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested)).reason)

            var captured: String? = null
            env.rewrite = { message -> message.also { if (it is PeerMessage.Connect) captured = it.ephemeral } }
            env.connect(password = null, requested).endSession(env, expectTrusted = true)
            // 换成另一个有效的点（上一次连接用过的）：被控端签的是被换过的转录，主控端验签不过。
            env.rewrite = { if (it is PeerMessage.Connect) it.copy(ephemeral = captured) else it }
            assertEquals(CloseReason.SECURITY_VIOLATION, assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested)).reason)
            assertEquals(1, env.approvals.size)
        }

    @Test
    fun revokedOrUnsavedTrustIsNotReported() =
        realTimeHandshakeTest { env ->
            env.answer = { Approval(it.requested, trustDevice = true) }
            env.trust.canSave = false
            env.connect(PASSWORD, requested).endSession(env, expectTrusted = false)

            env.trust.canSave = true
            env.connect(PASSWORD, requested).endSession(env, expectTrusted = true)
            env.trust.grants.clear()
            val outcome = assertIs<HandshakeOutcome.Failed>(env.connect(password = null, requested))
            assertEquals(RejectReason.NOT_TRUSTED, outcome.rejectReason, "取消信任后立即失效")
        }

    private fun HandshakeOutcome.established(expectTrusted: Boolean): SecureSession {
        val outcome = assertIs<HandshakeOutcome.Established>(this)
        assertEquals(expectTrusted, outcome.trusted)
        return outcome.session
    }

    private suspend fun HandshakeOutcome.endSession(
        env: HandshakeEnv,
        expectTrusted: Boolean,
    ) {
        established(expectTrusted).close()
        withTimeout(5_000) { env.endpoint.activeSession.first { it == null } }
    }
}
