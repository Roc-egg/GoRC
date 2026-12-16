package com.go.rc.server

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 服务端各组件的单元测试：设备登记、限流窗口、主机名与 IP 打码。 */
class ServerUnitTest {
    @Test
    fun registryKeepsBindingsAcrossRestarts() {
        val directory = createTempDirectory("gorc-registry").toFile()
        try {
            val path = File(directory, "devices.db").path
            val key = ByteArray(32) { it.toByte() }
            val first = DeviceRegistry(path).use { it.register(key, DevicePlatform.WINDOWS, "0.1.0", 1) }
            assertTrue(first.isNew, "首次登记应分配新设备码")
            assertNotNull(DeviceId.parse(first.deviceId.value), "设备码应通过 Luhn 校验")
            DeviceRegistry(path).use { registry ->
                val again = registry.register(key, DevicePlatform.WINDOWS, "0.2.0", 2)
                assertEquals(first.deviceId, again.deviceId, "重启后同一公钥应得到同一设备码")
                assertFalse(again.isNew)
                assertContentEquals(key, registry.publicKeyOf(first.deviceId), "应能按设备码查到登记公钥")
                assertEquals(1, registry.count())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun registryAllocatesDistinctIdsWithNonZeroLeadingDigit() {
        DeviceRegistry(":memory:").use { registry ->
            val ids = (0 until 500).map { index -> registry.register(keyFor(index), DevicePlatform.ANDROID, "0.1.0", 0).deviceId }
            assertEquals(500, ids.toSet().size, "不同公钥应得到不同设备码")
            assertTrue(ids.all { it.value.length == 9 && it.value[0] != '0' }, "设备码应为 9 位且首位不为 0")
        }
    }

    @Test
    fun windowStartsAtFirstRequestAndResetsAfterExpiry() {
        val window = FixedWindow(limit = 2, windowMillis = 1_000)
        assertTrue(window.tryAcquire(10_000))
        assertTrue(window.tryAcquire(10_500))
        assertFalse(window.tryAcquire(10_999), "窗口内第 3 次应被拒绝")
        assertTrue(window.tryAcquire(11_000), "窗口过期后应重新计数")
    }

    @Test
    fun purgeKeepsUnexpiredWindows() {
        val limiter = KeyedRateLimiter(limit = 1, windowMillis = 60_000)
        assertTrue(limiter.tryAcquire("a", 0))
        limiter.purge(30_000)
        assertFalse(limiter.tryAcquire("a", 30_001), "未过期的窗口不能被清理，否则等于重置配额")
        limiter.purge(60_000)
        assertTrue(limiter.tryAcquire("a", 60_001))
    }

    @Test
    fun hostnameIsTakenFromHostHeaderWithoutPort() {
        assertEquals("signal.example.com", SignalAuth.hostnameFromHostHeader("Signal.Example.com:443"))
        assertEquals("signal.example.com", SignalAuth.hostnameFromHostHeader("signal.example.com"))
        assertEquals("::1", SignalAuth.hostnameFromHostHeader("[::1]:21880"))
        assertEquals("192.168.1.5", SignalAuth.hostnameFromHostHeader("192.168.1.5:21880"))
    }

    @Test
    fun ipAddressesAreMaskedForLogs() {
        assertEquals("192.168.x.x", maskIp("192.168.1.23"))
        assertEquals("2001:db8:x:x", maskIp("2001:db8:85a3::8a2e:370:7334"))
        assertEquals("[ip]", maskIp("localhost"))
    }

    /** 前 4 字节写入序号，保证每把测试公钥互不相同。 */
    private fun keyFor(index: Int): ByteArray =
        ByteArray(32).also {
            it[0] = (index shr 24).toByte()
            it[1] = (index shr 16).toByte()
            it[2] = (index shr 8).toByte()
            it[3] = index.toByte()
        }
}
