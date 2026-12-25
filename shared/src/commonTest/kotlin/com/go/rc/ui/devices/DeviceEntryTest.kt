package com.go.rc.ui.devices

import com.go.rc.ConnectTarget
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.RecentConnection
import com.go.rc.data.TrustedHost
import com.go.rc.ui.home.RemoteDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 信任的设备、局域网设备与最近连接合成一张列表（docs/01 §8.3）。 */
class DeviceEntryTest {
    private val office = deviceId("98765432")
    private val phone = deviceId("20511847")

    @Test
    fun sameDeviceFromAllSourcesBecomesOneEntry() {
        val entries = mergeDevices(listOf(host("办公室", "fp", office)), listOf(lan("OFFICE-PC", "fp", office)), listOf(recent("旧名称", office)))
        val entry = entries.single()
        assertEquals("办公室", entry.name)
        assertTrue(entry.nearby)
        assertEquals(ConnectionPath.LAN_DIRECT, entry.path, "就在局域网里时显示局域网，而不是上次的链路")
        assertEquals(office.formatted(), entry.address)
    }

    @Test
    fun lanDeviceClaimingTrustedDeviceIdStaysSeparate() {
        // 局域网设备的设备码是对方自报的：身份指纹对不上，就不能顶着信任设备的名称出现，也不能带“免密”。
        val entries = mergeDevices(listOf(host("办公室", "fp", office)), listOf(lan("冒名的机器", "other", office)), listOf(recent("办公室", office)))
        assertEquals(2, entries.size)
        val impostor = entries.first { it.nearby }
        assertEquals("冒名的机器", impostor.name)
        assertNull(impostor.trusted)
        assertNull(impostor.recent)
        assertFalse(entries.first { it.trusted != null }.nearby)
    }

    /** 用密码连上过、对方没有说信任本机：认得出是哪台，但不标“免密”。 */
    @Test
    fun deviceThatNeverConfirmedTrustIsNotPasswordless() {
        val known = host("办公室", "fp", office).copy(confirmed = false)
        val entry = mergeDevices(listOf(known), listOf(lan("OFFICE-PC", "fp", null)), emptyList()).single()
        assertEquals("办公室", entry.name)
        assertFalse(entry.passwordless)
        assertFalse(DeviceFilter.PASSWORDLESS.accepts(entry))
        assertIs<ConnectTarget.Trusted>(RemoteDraft.forDevice(entry).target(), "仍先试免密，对方可能事后点了信任")
    }

    @Test
    fun nearbyDevicesComeFirstThenMostRecent() {
        val entries =
            mergeDevices(
                listOf(host("旧", "fp1", null, time = 10)),
                listOf(lan("附近", "fp2", null)),
                listOf(recent("新", phone, time = 20)),
            )
        assertEquals(listOf("附近", "新", "旧"), entries.map { it.name })
    }

    @Test
    fun keyStaysTheSameWhenDeviceEntersLan() {
        val trusted = listOf(host("办公室", "fp", office))
        val away = mergeDevices(trusted, emptyList(), emptyList()).single()
        val home = mergeDevices(trusted, listOf(lan("办公室", "fp", null)), emptyList()).single()
        assertEquals(away.key, home.key)
    }

    /** 只作主控端的设备列在最后，不能点开连接，也不冒充有链路。 */
    @Test
    fun controllerOnlyDeviceIsListedLastWithoutPath() {
        val iphone = lan("iPhone", "fp3", null).copy(platform = DevicePlatform.IOS, controllable = false)
        val entries = mergeDevices(emptyList(), listOf(iphone, lan("客厅", "fp2", null)), listOf(recent("手机", phone)))
        assertEquals(listOf("客厅", "手机", "iPhone"), entries.map { it.name })
        assertFalse(entries.last().controllable)
        assertNull(entries.last().path)
        assertTrue(DeviceFilter.NEARBY.accepts(entries.last()))
    }

    @Test
    fun filtersAndSearch() {
        val entries = mergeDevices(listOf(host("办公室", "fp", office)), listOf(lan("客厅 Mac", "fp2", null)), listOf(recent("", phone)))
        assertEquals(listOf("客厅 Mac"), entries.filter(DeviceFilter.NEARBY::accepts).map { it.name })
        assertEquals(listOf("办公室"), entries.filter(DeviceFilter.PASSWORDLESS::accepts).map { it.name })
        assertEquals(listOf("客厅 Mac"), entries.filter { it.matches(" mac ") }.map { it.name })
        // 设备码不管带不带空格都能找到；没有名称的显示设备码。
        val digits = phone.formatted().filter { it.isDigit() }
        assertEquals(listOf(phone.formatted()), entries.filter { it.matches(digits.drop(2)) }.map { it.name })
        assertEquals(listOf("客厅 Mac"), entries.filter { it.matches("192.168.1.20") }.map { it.name })
    }

    @Test
    fun openingAnEntryPicksTheRightTarget() {
        val entries = mergeDevices(listOf(host("办公室", "fp", office)), listOf(lan("客厅", "fp2", null)), listOf(recent("手机", phone)))
        val targets = entries.associate { it.name to RemoteDraft.forDevice(it) }
        assertIs<ConnectTarget.Trusted>(targets.getValue("办公室").target())
        assertEquals("fp2", assertIs<ConnectTarget.Lan>(targets.getValue("客厅").target()).fingerprint)
        assertEquals(phone, assertIs<ConnectTarget.Device>(targets.getValue("手机").target()).deviceId)
        assertEquals("手机", targets.getValue("手机").peerName(entries))
        // 改动输入框就不再是选中的那台设备。
        assertNull(RemoteDraft(text = "192.168.1.99").peerName(entries))
    }

    private fun deviceId(digits: String): DeviceId = (0..9).firstNotNullOf { DeviceId.parse("$digits$it") }

    private fun host(
        name: String,
        fingerprint: String,
        deviceId: DeviceId?,
        time: Long = 1,
    ) = TrustedHost("key-$fingerprint", fingerprint, name, DevicePlatform.WINDOWS, deviceId, null, time)

    private fun lan(
        name: String,
        fingerprint: String,
        deviceId: DeviceId?,
    ) = LanDevice(name, DevicePlatform.MACOS, deviceId, fingerprint, checkNotNull(LanAddress.parse("192.168.1.20")))

    private fun recent(
        name: String,
        deviceId: DeviceId,
        time: Long = 1,
    ) = RecentConnection(name, deviceId, ConnectionPath.RELAY, time, DevicePlatform.ANDROID)
}
