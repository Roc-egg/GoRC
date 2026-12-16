package com.go.rc.core.session

import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.RejectReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class SessionReducerTest {
    private val target = SessionTarget(deviceId = DeviceId.fromBody("12345678"))
    private val granted = SessionPermission.ATTENDED_DEFAULT

    private fun run(vararg events: SessionEvent): SessionState =
        events.fold(SessionState.Idle as SessionState) { state, event -> SessionReducer.reduce(state, event) }

    private fun connected(path: ConnectionPath = ConnectionPath.P2P) =
        run(
            SessionEvent.Start(target),
            SessionEvent.PeerResolved,
            SessionEvent.AuthSucceeded,
            SessionEvent.Approved(granted),
            SessionEvent.TransportConnected(path),
        )

    @Test
    fun happyPathReachesConnected() {
        assertEquals(SessionState.Connected(target, granted, ConnectionPath.P2P), connected())
    }

    @Test
    fun pathUpgradeKeepsSessionConnected() {
        val upgraded = SessionReducer.reduce(connected(ConnectionPath.RELAY), SessionEvent.TransportConnected(ConnectionPath.P2P))
        assertEquals(ConnectionPath.P2P, assertIs<SessionState.Connected>(upgraded).path)
    }

    @Test
    fun reconnectRecoversOrGivesUp() {
        val lost = SessionReducer.reduce(connected(), SessionEvent.TransportLost)
        assertEquals(1, assertIs<SessionState.Reconnecting>(lost).attempt)
        assertIs<SessionState.Connected>(SessionReducer.reduce(lost, SessionEvent.TransportConnected(ConnectionPath.RELAY)))

        var state: SessionState = lost
        repeat(SessionReducer.MAX_RECONNECT_ATTEMPTS) { state = SessionReducer.reduce(state, SessionEvent.TransportLost) }
        assertEquals(SessionState.Closed(CloseReason.NETWORK_FAILED), state)
    }

    @Test
    fun rejectionCarriesReason() {
        val state = run(SessionEvent.Start(target), SessionEvent.PeerResolved, SessionEvent.Rejected(RejectReason.BAD_PASSWORD))
        assertEquals(SessionState.Closed(CloseReason.REJECTED, RejectReason.BAD_PASSWORD), state)
    }

    @Test
    fun setupTimeoutOnlyAppliesBeforeConnected() {
        assertEquals(SessionState.Closed(CloseReason.TIMEOUT), run(SessionEvent.Start(target), SessionEvent.SetupTimeout))
        assertIs<SessionState.Connected>(SessionReducer.reduce(connected(), SessionEvent.SetupTimeout))
    }

    @Test
    fun outOfOrderEventsAreIgnored() {
        val resolving = run(SessionEvent.Start(target))
        assertEquals(resolving, SessionReducer.reduce(resolving, SessionEvent.Approved(granted)))
        assertEquals(SessionState.Idle, SessionReducer.reduce(SessionState.Idle, SessionEvent.LocalHangup))
    }

    @Test
    fun closedIsTerminal() {
        val closed = SessionReducer.reduce(connected(), SessionEvent.Failed(CloseReason.SECURITY_VIOLATION))
        assertEquals(closed, SessionReducer.reduce(closed, SessionEvent.Start(target)))
        assertEquals(closed, SessionReducer.reduce(closed, SessionEvent.TransportConnected(ConnectionPath.LAN_DIRECT)))
    }

    @Test
    fun targetNeedsDeviceIdOrLanAddress() {
        assertFailsWith<IllegalArgumentException> { SessionTarget() }
    }
}
