package com.go.rc.core.signal

import com.go.rc.core.model.DevicePlatform
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 桌面浏览局域网设备（ADR-029）：应答的解析，以及设备何时出现、何时离开。 */
class MdnsBrowserTest {
    private val tracker = MdnsTracker()

    @Test
    fun completeResponseAddsDevice() {
        assertTrue(receive(response(), now = 0))
        val device = tracker.devices.single()
        assertEquals("荣耀 Magic8", device.name)
        assertEquals(DevicePlatform.ANDROID, device.platform)
        assertEquals(LanAddress("192.168.1.20", 21900), device.address)
        assertFalse(receive(response(), now = 1), "重复的应答不算变化")
    }

    /** 原来的缺陷：地址、端口的有效期比 PTR 短，过期移除后同一台设备再应答就不再出现。 */
    @Test
    fun deviceReturnsAfterBeingRemoved() {
        receive(response(), now = 0)
        assertFalse(tracker.expire(MdnsTracker.EXPIRE_MILLIS), "刚好到时限还算在线")
        assertTrue(tracker.expire(MdnsTracker.EXPIRE_MILLIS + 1))
        assertEquals(emptyList(), tracker.devices)
        assertTrue(receive(response(), now = 100_000))
        assertEquals(1, tracker.devices.size)
    }

    @Test
    fun answeringKeepsDeviceOnline() {
        for (time in 0L..200_000L step 10_000L) {
            receive(response(), time)
            tracker.expire(time + 9_000)
            assertEquals(1, tracker.devices.size, "$time 毫秒时应在线")
        }
        // 只有 PTR 的应答（带已知答案的查询）也说明对方还在。
        receive(response(complete = false), now = 230_000)
        assertFalse(tracker.expire(260_000))
    }

    @Test
    fun goodbyeRemovesDeviceAtOnce() {
        receive(response(), now = 0)
        assertTrue(receive(response(ttl = 0), now = 10))
        assertEquals(emptyList(), tracker.devices)
    }

    @Test
    fun prefersTheAddressThatAnswered() {
        val packet = response(addresses = listOf("10.8.0.2", "192.168.1.20"))
        receive(packet, now = 0)
        assertEquals(
            "192.168.1.20",
            tracker.devices
                .single()
                .address.host,
        )
    }

    @Test
    fun movedDeviceUpdatesItsAddress() {
        receive(response(), now = 0)
        assertTrue(receive(response(addresses = listOf("192.168.1.35")), now = 10, source = "192.168.1.35"))
        assertEquals(
            "192.168.1.35",
            tracker.devices
                .single()
                .address.host,
        )
    }

    @Test
    fun ignoresQueriesAndOtherServices() {
        val query = MdnsCodec.query()
        assertNull(MdnsCodec.parse(query, query.size), "查询不是应答")
        assertFalse(receive(response(service = "_http"), now = 0))
        assertFalse(receive(response(complete = false), now = 0), "没有地址的新设备还不能连，等下一次应答")
    }

    /** 包来自网络：截断、改坏任何一个字节都不能抛出异常或死循环。 */
    @Test
    fun malformedPacketsAreIgnored() {
        val packet = response()
        for (length in packet.indices) MdnsCodec.parse(packet, length)
        val random = Random(7)
        repeat(20_000) {
            val broken = packet.copyOf()
            repeat(1 + random.nextInt(4)) { broken[random.nextInt(broken.size)] = random.nextInt().toByte() }
            tracker.onPacket(broken, broken.size, "192.168.1.20", it.toLong())
        }
        // 指向自己的压缩指针。
        val loop =
            ByteArray(14).also {
                it[2] = 0x84.toByte()
                it[7] = 1
                it[12] = 0xC0.toByte()
                it[13] = 12
            }
        assertNull(MdnsCodec.parse(loop, loop.size))
    }

    @Test
    fun forgedResponsesCannotGrowTheListForever() {
        repeat(MdnsTracker.MAX_DEVICES + 50) { receive(response(instance = "设备 $it"), now = 0) }
        assertEquals(MdnsTracker.MAX_DEVICES, tracker.devices.size)
    }

    private fun receive(
        packet: ByteArray,
        now: Long,
        source: String = "192.168.1.20",
    ) = tracker.onPacket(packet, packet.size, source, now)

    /** 按 Android 应答的样子拼一个包：PTR 在前，SRV、TXT、A 在附加记录里，名称用压缩指针。 */
    private fun response(
        instance: String = "荣耀 Magic8",
        service: String = "_gorc",
        ttl: Int = 120,
        complete: Boolean = true,
        addresses: List<String> = listOf("192.168.1.20"),
    ): ByteArray {
        val out = mutableListOf<Byte>()

        fun u16(value: Int) {
            out += (value shr 8).toByte()
            out += value.toByte()
        }

        fun label(text: String) {
            val bytes = text.encodeToByteArray()
            out += bytes.size.toByte()
            out += bytes.toList()
        }

        fun pointer(at: Int) = u16(0xC000 or at)

        fun record(
            type: Int,
            recordTtl: Int,
            data: () -> Unit,
        ) {
            u16(type)
            u16(0x8001)
            u16(0)
            u16(recordTtl)
            val sizeAt = out.size
            u16(0)
            data()
            val size = out.size - sizeAt - 2
            out[sizeAt] = (size shr 8).toByte()
            out[sizeAt + 1] = size.toByte()
        }
        u16(0)
        u16(0x8400)
        u16(0)
        u16(1)
        u16(0)
        u16(if (complete) 2 + addresses.size else 0)
        val serviceAt = out.size
        label(service)
        label("_tcp")
        val localAt = out.size
        label("local")
        out += 0
        var instanceAt = 0
        record(12, if (ttl == 0) 0 else 4500) {
            instanceAt = out.size
            label(instance)
            pointer(serviceAt)
        }
        if (!complete) return out.toByteArray()
        var hostAt = 0
        pointer(instanceAt)
        record(33, ttl) {
            u16(0)
            u16(0)
            u16(21900)
            hostAt = out.size
            label("Android_1")
            pointer(localAt)
        }
        pointer(instanceAt)
        record(16, ttl) { listOf("v=1", "fp=0123456789abcdef", "p=android", "n=$instance", "id=").forEach(::label) }
        addresses.forEach { address ->
            pointer(hostAt)
            record(1, ttl) { address.split('.').forEach { out += it.toInt().toByte() } }
        }
        return out.toByteArray()
    }
}
