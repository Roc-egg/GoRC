package com.go.rc

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** “强制中继”（docs/02 §5.2）打开后怎么找对方。 */
class RelayOnlyTest {
    private val id = assertNotNull(DeviceId.parse("123456782"))
    private val address = LanAddress("192.168.1.20", 21900)

    @Test
    fun relayOnlyTurnsOffLanConnections() {
        assertTrue(AppSettings().acceptsLan)
        assertFalse(AppSettings(forceRelay = true).acceptsLan, "发布本机就等于公开了地址")
        assertTrue(AppSettings(forceRelay = true, lanOnly = true).acceptsLan, "仅局域网时没有服务器，也就没有中继")
        assertFalse(AppSettings(forceRelay = true, lanOnly = true).relayOnly)
    }

    @Test
    fun lanDevicesAreReachedByTheirDeviceCode() {
        assertEquals(id, relayTarget(ConnectTarget.Device(id, lanHint = address), null, emptyList()), "不试粘贴来的局域网地址")
        val nearby = LanDevice("电脑", DevicePlatform.WINDOWS, id, fingerprint = "0123456789abcdef", address)
        assertEquals(id, relayTarget(ConnectTarget.Lan(address), null, listOf(nearby)))
        assertNull(relayTarget(ConnectTarget.Lan(address), null, emptyList()), "只知道地址就连不了")
    }
}
