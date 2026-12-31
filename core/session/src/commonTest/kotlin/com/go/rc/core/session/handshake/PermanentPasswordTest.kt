package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 固定密码（ADR-046）与全局锁定（docs/03 §7）。 */
class PermanentPasswordTest {
    @Test
    fun connectsWithoutAsking() =
        realTimeHandshakeTest { env ->
            env.permanentPassword = FIXED
            val requested = setOf(SessionPermission.CONTROL_INPUT, SessionPermission.CLIPBOARD)
            val session = assertIs<HandshakeOutcome.Established>(env.connect(" $FIXED ", requested)).session
            assertTrue(env.approvals.isEmpty(), "没有人在旁边，不能等人点接受")
            assertEquals(requested + SessionPermission.VIEW_SCREEN, session.granted)
            val controlled = assertNotNull(withTimeout(5_000) { env.endpoint.activeSession.first { it != null } })
            assertEquals(false, controlled.confirmed, "没有人当面点过，结束后还要问要不要信任")
            assertTrue(env.trust.grants.isEmpty(), "不因此就信任对方")
            session.close()
        }

    @Test
    fun temporaryPasswordStillAsks() =
        realTimeHandshakeTest { env ->
            env.permanentPassword = FIXED
            val session = assertIs<HandshakeOutcome.Established>(env.connect(PASSWORD)).session
            assertEquals(1, env.approvals.size)
            assertEquals(true, assertNotNull(withTimeout(5_000) { env.endpoint.activeSession.first { it != null } }).confirmed)
            session.close()
        }

    @Test
    fun wrongOrMissingPermanentPasswordIsRejected() =
        realTimeHandshakeTest { env ->
            // 没有设的时候也说密码错误：多半是临时密码输错了一位。
            assertEquals(RejectReason.BAD_PASSWORD, assertIs<HandshakeOutcome.Failed>(env.connect(FIXED)).rejectReason)
            env.permanentPassword = FIXED
            assertEquals(RejectReason.BAD_PASSWORD, assertIs<HandshakeOutcome.Failed>(env.connect(FIXED.uppercase())).rejectReason)
            assertTrue(env.approvals.isEmpty())
        }

    /** 用户当面取消过的权限，不因为换成固定密码就给出去。 */
    @Test
    fun declinedPermissionsStayDeclined() =
        realTimeHandshakeTest { env ->
            env.permanentPassword = FIXED
            val both = setOf(SessionPermission.CONTROL_INPUT, SessionPermission.CLIPBOARD)
            env.trust.grants[env.controllerKey.toList()] = TrustGrant(both, setOf(SessionPermission.CONTROL_INPUT))
            val session = assertIs<HandshakeOutcome.Established>(env.connect(FIXED, both)).session
            assertEquals(setOf(SessionPermission.CONTROL_INPUT, SessionPermission.VIEW_SCREEN), session.granted)
            session.close()
        }

    @Test
    fun verifierSurvivesStorage() =
        realTimeHandshakeTest { env ->
            val record = Spake2Plus.register(env.crypto, FIXED.encodeToByteArray())
            val stored = record.encode()
            val back = assertNotNull(PasswordVerifier.decode(stored))
            assertContentEquals(record.salt, back.salt)
            assertEquals(record.params, back.params)
            assertContentEquals(stored, back.encode())
            assertNull(PasswordVerifier.decode(stored.copyOf(stored.size - 1)))
            assertNull(PasswordVerifier.decode(ByteArray(0)))
            assertNull(PasswordVerifier.decode(stored.copyOf().also { it[0] = 9 }), "以后的格式")
        }

    private companion object {
        const val FIXED = "Home-server 2026"
    }
}
