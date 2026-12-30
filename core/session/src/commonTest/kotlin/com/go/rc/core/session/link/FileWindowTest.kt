package com.go.rc.core.session.link

import com.go.rc.core.protocol.file.FileProtocol
import kotlin.test.Test
import kotlin.test.assertTrue

/** 在仿真的线路上跑：一个先进先出的瓶颈队列，加固定的来回时间。 */
class FileWindowTest {
    private class Result(
        /** 用掉了线路的多少。 */
        val utilization: Double,
        /** 稳定之后文件造成的排队时间（毫秒）的最大值与平均值。 */
        val worstQueue: Double,
        val meanQueue: Double,
    )

    private fun simulate(
        bitsPerSecond: Long,
        roundTripMillis: Long,
        seconds: Int = 20,
    ): Result {
        val window = FileWindow()
        val chunk = FileProtocol.MAX_CHUNK_DATA.toLong()
        val serialize = chunk * 8 * 1_000_000 / bitsPerSecond
        val roundTrip = roundTripMillis * 1000
        val end = seconds * 1_000_000L
        val warm = end / 4
        val acks = ArrayDeque<Pair<Long, Long>>() // 确认到达的时刻、发出的时刻
        var now = 0L
        var busyUntil = 0L
        var inFlight = 0L
        var delivered = 0L
        val queues = mutableListOf<Double>()
        while (now < end) {
            while (inFlight + chunk <= window.limit) {
                val started = maxOf(now, busyUntil)
                busyUntil = started + serialize
                acks.addLast(busyUntil + roundTrip to now)
                inFlight += chunk
                if (now > warm) queues += (started - now) / 1000.0
            }
            window.onBlocked()
            val (at, sentAt) = acks.removeFirst()
            now = maxOf(now, at)
            inFlight -= chunk
            if (now > warm) delivered += chunk
            window.onAck(now - sentAt, now)
        }
        val seconds2 = (end - warm) / 1e6
        return Result(delivered * 8 / seconds2 / bitsPerSecond, queues.max(), queues.average())
    }

    @Test
    fun fillsTheLinkWithoutBuildingALongQueue() {
        for ((mbps, roundTrip) in listOf(5L to 20L, 20L to 5L, 20L to 60L, 100L to 2L, 100L to 40L, 300L to 10L, 900L to 1L)) {
            val result = simulate(mbps * 1_000_000, roundTrip)
            val name = "$mbps Mbps / $roundTrip ms：用掉 ${result.utilization}，排队平均 ${result.meanQueue}、最多 ${result.worstQueue} ms"
            println(name)
            assertTrue(result.utilization > 0.85, name)
            assertTrue(result.meanQueue < 50 && result.worstQueue < 110, name)
        }
    }

    /** 1 Mbps 上一块就要 131 ms，做不到 40 ms；至少不能一次塞进去几秒钟的数据。 */
    @Test
    fun staysSmallOnASlowLink() {
        val result = simulate(1_000_000, 50)
        assertTrue(result.utilization > 0.85 && result.worstQueue < 400, "排队 ${result.worstQueue} ms，用掉 ${result.utilization}")
    }

    /** 线路很快、但一次没有多少要发时，不能凭空放宽：下次一口气发出去就排队了。 */
    @Test
    fun doesNotGrowWithoutBeingFull() {
        val window = FileWindow()
        repeat(1_000) { window.onAck(1_000, it * 2_000L) }
        assertTrue(window.limit == FileWindow.START, "${window.limit}")
    }
}
