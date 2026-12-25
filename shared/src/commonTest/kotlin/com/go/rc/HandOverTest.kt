package com.go.rc

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.TrustGrant
import com.go.rc.core.session.handshake.TrustedControllers
import com.go.rc.core.session.handshake.VerifiedPeer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 会话交给另一个进程（ADR-032）：主控端自动重连，接手的进程只认刚才那一台、只认一次。 */
class HandOverTest {
    private val moved = HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.BUSY, movedTo = 50123)
    private val key = ByteArray(32) { it.toByte() }
    private val peer = VerifiedPeer(PeerAddress.Lan("192.168.1.2", 1, 1), key, "Mac", DevicePlatform.MACOS)
    private val grant = TrustGrant(setOf(SessionPermission.VIEW_SCREEN), setOf(SessionPermission.VIEW_SCREEN))

    private class Stored : TrustedControllers {
        val saved = mutableListOf<VerifiedPeer>()
        var known: TrustGrant? = null

        override suspend fun find(publicKey: ByteArray): TrustGrant? = known

        override suspend fun remember(
            peer: VerifiedPeer,
            grant: TrustGrant,
        ): Boolean = saved.add(peer)
    }

    @Test
    fun ordinaryOutcomesAreNotRetried() =
        runTest {
            val busy = HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.BUSY)
            assertSame(busy, followHandOver(busy) { error("没有要求换地方就不应重连") })
        }

    @Test
    fun keepsTryingUntilTheNewProcessIsReady() =
        runTest {
            val declined = HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.USER_DECLINED)
            var attempts = 0
            val outcome =
                followHandOver(moved) { port ->
                    assertEquals(50123, port)
                    attempts++
                    when (attempts) {
                        1 -> null
                        2 -> HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.NOT_TRUSTED)
                        else -> declined
                    }
                }
            assertSame(declined, outcome)
            assertEquals(3, attempts)
        }

    @Test
    fun givesUpWhenTheNewProcessNeverAnswers() =
        runTest {
            assertSame(moved, followHandOver(moved, timeoutMillis = 5_000) { null })
        }

    @Test
    fun expectedControllerIsAdmittedOnceWithoutBecomingTrusted() =
        runTest {
            val stored = Stored()
            val expected = ExpectedController()
            val controllers = ExpectingControllers(stored, expected)
            assertNull(controllers.find(key))
            expected.expect(encodePublicKey(key), grant)
            assertEquals(grant, controllers.find(key))
            assertNull(controllers.find(ByteArray(32)), "别的设备不能借用")

            assertFalse(controllers.remember(peer, grant), "这次同意不等于信任")
            assertTrue(stored.saved.isEmpty())

            assertFalse(expected.consume(encodePublicKey(ByteArray(32))))
            assertTrue(expected.consume(encodePublicKey(key)))
            assertFalse(expected.consume(encodePublicKey(key)), "只能用一次")
            assertNull(controllers.find(key))
        }

    @Test
    fun trustedControllerStaysTrustedAfterHandOver() =
        runTest {
            val stored = Stored().apply { known = grant }
            val controllers = ExpectingControllers(stored, ExpectedController())
            assertNotNull(controllers.find(key))
            assertTrue(controllers.remember(peer, grant), "本来就信任的设备照常更新记录")
        }
}
