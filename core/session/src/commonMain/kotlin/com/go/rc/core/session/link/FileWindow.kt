package com.go.rc.core.session.link

import com.go.rc.core.protocol.file.FileProtocol

/**
 * 发文件时允许多少字节“在路上”（docs/03 §9.5）：发出去了，对方还没确认写进磁盘。
 *
 * 所有数据通道共用一个 SCTP 关联、排同一个队，路由器里也是同一个队：文件发得越急，键鼠与画面等得越久。
 * 这里按延迟而不是丢包来收放——往返比最近见过的最短值多出来的部分就是在排队，超过目标就收窄，离目标还远就放宽。
 * 每个往返只调一次，否则同一次排队会被算好几遍。
 *
 * 纯逻辑，时刻由调用方给出。
 */
internal class FileWindow {
    /** 现在允许的在途字节数。 */
    var limit: Long = START
        private set

    /** 最短往返要忘得掉：换了网络、路径变长之后，旧的最小值会让人以为一直在排队。 */
    private val minimums = LongArray(BASE_BUCKETS) { Long.MAX_VALUE }
    private var bucket = 0
    private var bucketStartedAt = 0L
    private var started = false

    private var roundStartedAt = 0L
    private var roundMinimum = Long.MAX_VALUE
    private var limited = false

    /** 还没有遇到过排队：每个往返翻倍，尽快用满线路。 */
    private var ramping = true

    /** 想发却因为窗口满了没发成。没有用满时不放宽：那时的往返说明不了线路还装得下更多。 */
    fun onBlocked() {
        limited = true
    }

    /** 收到一次确认，[roundTripMicros] 为它确认的最后一块从发出到现在的时间。 */
    fun onAck(
        roundTripMicros: Long,
        nowMicros: Long,
    ) {
        if (roundTripMicros < 0) return
        rememberMinimum(roundTripMicros, nowMicros)
        roundMinimum = minOf(roundMinimum, roundTripMicros)
        if (nowMicros - roundStartedAt < roundTripMicros) return
        adjust(roundMinimum)
        roundStartedAt = nowMicros
        roundMinimum = Long.MAX_VALUE
        limited = false
    }

    private fun adjust(roundTrip: Long) {
        val base = minimums.min()
        val queued = roundTrip - base
        when {
            queued > TARGET_MICROS -> {
                ramping = false
                // 缩到排队正好剩下目标那么多；一次最多减半，偶尔一次抖动不至于从头来过。
                val ratio = ((base + TARGET_MICROS).toDouble() / roundTrip).coerceAtLeast(0.5)
                limit = (limit * ratio).toLong()
            }

            queued < TARGET_MICROS / 2 && limited -> {
                limit += if (ramping) limit else maxOf(FileProtocol.MAX_CHUNK_DATA.toLong(), limit / 8)
            }
        }
        limit = limit.coerceIn(MIN, MAX)
    }

    private fun rememberMinimum(
        roundTrip: Long,
        now: Long,
    ) {
        if (!started) {
            started = true
            bucketStartedAt = now
            roundStartedAt = now - roundTrip
        }
        if (now - bucketStartedAt >= BASE_BUCKET_MICROS) {
            bucket = (bucket + 1) % BASE_BUCKETS
            minimums[bucket] = Long.MAX_VALUE
            bucketStartedAt = now
        }
        minimums[bucket] = minOf(minimums[bucket], roundTrip)
    }

    companion object {
        const val MIN = 32L * 1024
        const val START = 128L * 1024
        const val MAX = 8L * 1024 * 1024

        /** 允许文件造成的排队时间：再长，拖动窗口、打字就感觉得到了。 */
        const val TARGET_MICROS = 40_000L

        private const val BASE_BUCKETS = 4
        private const val BASE_BUCKET_MICROS = 15_000_000L
    }
}
