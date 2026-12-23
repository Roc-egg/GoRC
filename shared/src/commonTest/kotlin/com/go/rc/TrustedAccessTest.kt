package com.go.rc

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.TrustedHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 哪些目标走免密连接、连到哪个地址（docs/01 §7.3）。 */
class TrustedAccessTest {
    private val deviceId = DeviceId.fromBody("12345678")
    private val phone =
        TrustedHost("key", "0123456789abcdef", "手机", DevicePlatform.ANDROID, deviceId, "192.168.1.20", lastConnectedAtMillis = 1)
    private val oldAddress = LanAddress("192.168.1.20")
    private val newAddress = LanAddress("192.168.1.35", 30000)

    private fun discovered(
        fingerprint: String,
        address: LanAddress,
    ) = LanDevice("手机", DevicePlatform.ANDROID, deviceId = null, fingerprint, address)

    @Test
    fun followsTheDeviceToItsNewAddress() {
        assertEquals(
            listOf(newAddress, oldAddress),
            phone.lanAddresses(listOf(discovered(phone.fingerprint, newAddress))),
            "先试发现的新地址；它可能到不了（多网卡、VPN），再试上次连上的",
        )
        assertEquals(listOf(oldAddress), phone.lanAddresses(listOf(discovered(phone.fingerprint, oldAddress))), "同一个地址不试两遍")
        assertEquals(listOf(oldAddress), phone.lanAddresses(emptyList()), "没有发现时试上次的地址")
        assertEquals(emptyList(), phone.copy(lanAddress = null).lanAddresses(emptyList()))
    }

    @Test
    fun recognizesTrustedDeviceHoweverItIsChosen() {
        val hosts = listOf(phone)
        val lan = listOf(discovered(phone.fingerprint, newAddress))
        assertEquals(phone, trustedHostFor(ConnectTarget.Trusted(phone), hosts, emptyList()))
        assertEquals(phone, trustedHostFor(ConnectTarget.Device(deviceId), hosts, emptyList()))
        assertEquals(phone, trustedHostFor(ConnectTarget.Lan(newAddress, fingerprint = phone.fingerprint), hosts, emptyList()))
        assertEquals(phone, trustedHostFor(ConnectTarget.Lan(newAddress), hosts, lan), "手动输入的地址按发现列表认")
    }

    /** 上次的地址可能已经分给了别的设备：手动输入它时不能当成信任的设备，照常询问密码。 */
    @Test
    fun rememberedAddressAloneDoesNotIdentifyADevice() {
        val other = listOf(discovered("fedcba9876543210", oldAddress))
        assertNull(trustedHostFor(ConnectTarget.Lan(oldAddress), listOf(phone), emptyList()))
        assertNull(trustedHostFor(ConnectTarget.Lan(oldAddress), listOf(phone), other))
        assertNull(trustedHostFor(ConnectTarget.Device(DeviceId.fromBody("87654321")), listOf(phone), other))
    }

    @Test
    fun publicKeyEncodingRoundTrips() {
        val key = ByteArray(32) { (it * 7).toByte() }
        assertEquals(key.toList(), decodePublicKey(encodePublicKey(key))?.toList())
        assertNull(decodePublicKey("AAEC"), "长度不对的不是身份公钥")
        assertNull(decodePublicKey("不是 base64"))
    }
}
