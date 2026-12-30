package com.go.rc.ui.session

import com.go.rc.AppSettings
import com.go.rc.ConnectRequest
import com.go.rc.ConnectTarget
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.signal.LanAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 标签页的摆放（ADR-042）。不真的连接：不安全的网页里发起连接会当场失败，标签照样留着。 */
class OpenSessionsTest {
    private val sessions =
        OpenSessions(
            ConnectContext(
                CoroutineScope(Dispatchers.Unconfined),
                services = { error("不该发起连接") },
                filesHost = null,
                secureContext = false,
                settings = { AppSettings() },
                lanDevices = { emptyList() },
                trustedHosts = { emptyList() },
                localStatus = { LocalDeviceStatus(null, ServerConnection.LAN_ONLY) },
            ),
        )
    private val window = SessionWindow().also { sessions.windows += it }

    private fun open(
        name: String,
        into: SessionWindow = window,
    ): SessionTab {
        sessions.connect(into, ConnectRequest(ConnectTarget.Lan(LanAddress("192.168.1.20", 21900))), name, null)
        return into.tabs.last()
    }

    @Test
    fun newTabsComeToTheFront() {
        val first = open("甲")
        val requests = window.requests
        val second = open("乙")
        assertEquals(listOf(first, second), window.tabs.toList())
        assertSame(second, window.active)
        assertTrue(window.requests > requests)
    }

    /** 关掉正在看的，换到右边那个；最右边的关掉就换到左边。关掉后台的不影响正在看的。 */
    @Test
    fun closingATabShowsItsNeighbour() {
        val (a, b, c) = listOf(open("甲"), open("乙"), open("丙"))
        window.active = b
        sessions.close(b)
        assertSame(c, window.active)
        sessions.close(c)
        assertSame(a, window.active)
        val d = open("丁")
        sessions.close(a)
        assertSame(d, window.active)
    }

    @Test
    fun closingTheLastTabClosesTheWindow() {
        sessions.close(open("甲"))
        assertTrue(sessions.isEmpty)
        assertNull(sessions.focused)
    }

    @Test
    fun aTabMovesToItsOwnWindow() {
        val a = open("甲")
        assertFalse(sessions.canMove(a))
        val b = open("乙")
        sessions.moveToNewWindow(b)
        assertEquals(listOf(listOf(a), listOf(b)), sessions.windows.map { it.tabs.toList() })
        assertSame(a, window.active)
        assertSame(sessions.windows.last(), sessions.focused)
        // 新的连接开在用户最后在用的窗口里。
        sessions.focused = window
        sessions.closeWindow(sessions.windows.last())
        assertEquals(listOf(window), sessions.windows.toList())
        assertSame(window, sessions.focused)
    }

    @Test
    fun closingTheOthersKeepsOnlyThisTab() {
        val (_, b) = listOf(open("甲"), open("乙"), open("丙"))
        sessions.closeOthers(b)
        assertEquals(listOf(b), window.tabs.toList())
        assertSame(b, window.active)
    }
}
