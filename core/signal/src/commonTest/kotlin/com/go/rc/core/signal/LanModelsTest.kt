package com.go.rc.core.signal

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanModelsTest {
    @Test
    fun lanAddressAcceptsOnlyLocalHosts() {
        assertEquals(LanAddress("192.168.1.20"), LanAddress.parse(" 192.168.1.20 "))
        assertEquals(LanAddress("10.0.0.5", 30000), LanAddress.parse("10.0.0.5:30000"))
        assertEquals(LanAddress("mac-mini.local"), LanAddress.parse("Mac-Mini.local"))
        assertEquals("ws://192.168.1.20:21900/v1/lan", LanAddress("192.168.1.20").endpoint)
        // 默认端口在显示与复制时省略。
        assertEquals("192.168.1.20", LanAddress("192.168.1.20").toString())
        assertEquals("192.168.1.20:30000", LanAddress("192.168.1.20", 30000).toString())

        assertNull(LanAddress.parse("8.8.8.8"), "公网地址不能明文直连")
        assertNull(LanAddress.parse("123456789"), "设备码不是地址")
        assertNull(LanAddress.parse("192.168.1.20:0"))
        assertNull(LanAddress.parse("192.168.1.20:70000"))
        assertNull(LanAddress.parse("192.168.1"))
        assertNull(LanAddress.parse("ws://192.168.1.20"))
        assertNull(LanAddress.parse("[fe80::1]:21900"))
        assertNull(LanAddress.parse(""))
    }

    @Test
    fun txtRecordRoundTrips() {
        val deviceId = DeviceId.fromBody("12345678")
        val advertisement = LanAdvertisement(21900, "客厅 Mac", DevicePlatform.MACOS, "0123456789abcdef", deviceId)
        val txt = LanTxt.encode(advertisement)
        assertEquals(mapOf("v" to "1", "id" to deviceId.toString(), "fp" to "0123456789abcdef", "p" to "macos", "n" to "客厅 Mac"), txt)
        val device = assertNotNull(LanTxt.decode(txt, "192.168.1.20", 21900))
        assertEquals(LanDevice("客厅 Mac", DevicePlatform.MACOS, deviceId, "0123456789abcdef", LanAddress("192.168.1.20")), device)
    }

    /** 只作主控端的设备也发布自己（ADR-030）；`v` 不是 1，旧版本会忽略，不会当成可以连接的设备。 */
    @Test
    fun picksTheAddressOnTheSameSubnet() {
        val reported = listOf("172.17.12.1", "192.168.31.8")
        assertEquals("192.168.31.8", preferSameSubnet(reported, listOf("10.0.0.5", "192.168.31.2")))
        assertEquals("172.17.12.1", preferSameSubnet(reported, listOf("10.0.0.5")), "都不同网段时取第一个")
        assertNull(preferSameSubnet(emptyList(), listOf("10.0.0.5")))
    }

    @Test
    fun viewOnlyDevicesStayConnectableForOlderVersions() {
        val advertisement = LanAdvertisement(21900, "Mate", DevicePlatform.HARMONY_OS, "0123456789abcdef", null, acceptsInput = false)
        val txt = LanTxt.encode(advertisement)
        // 旧版本只认 v=1：必须保持 1，否则它们看不到能连的设备。
        assertEquals("1", txt["v"])
        val device = assertNotNull(LanTxt.decode(txt, "192.168.1.8", 21900))
        assertTrue(device.controllable)
        assertFalse(device.acceptsInput)
        val normal = LanTxt.encode(advertisement.copy(acceptsInput = true))
        assertTrue(assertNotNull(LanTxt.decode(normal, "192.168.1.8", 21900)).acceptsInput)
    }

    @Test
    fun controllerOnlyDeviceIsMarkedAndHiddenFromOlderVersions() {
        val advertisement = LanAdvertisement(21900, "iPhone", DevicePlatform.IOS, "0123456789abcdef", null, controllable = false)
        val txt = LanTxt.encode(advertisement)
        assertEquals("2", txt["v"])
        val device = assertNotNull(LanTxt.decode(txt, "192.168.1.30", 21900))
        assertFalse(device.controllable)
        assertEquals(DevicePlatform.IOS, device.platform)
    }

    @Test
    fun malformedTxtRecordsAreIgnoredOrDegraded() {
        val good = mapOf("v" to "1", "fp" to "0123456789abcdef", "p" to "windows", "n" to "PC")
        assertNull(LanTxt.decode(good + ("v" to "3"), "192.168.1.20", 21900), "未来版本的记录不认")
        assertNull(LanTxt.decode(good + ("fp" to "XYZ"), "192.168.1.20", 21900))
        assertNull(LanTxt.decode(good, "8.8.8.8", 21900), "公网地址的记录不认")
        // 未知平台、无效设备码按缺省处理，设备仍然可以连接。
        val degraded = assertNotNull(LanTxt.decode(good + ("p" to "plan9") + ("id" to "123"), "192.168.1.20", 21900))
        assertNull(degraded.platform)
        assertNull(degraded.deviceId)
    }

    @Test
    fun fingerprintIsFirstEightBytesInLowercaseHex() {
        val hash = ByteArray(32) { (it * 17).toByte() }
        assertEquals("00112233445566778899aabbccddeeff".take(16), lanFingerprint(hash))
    }
}
