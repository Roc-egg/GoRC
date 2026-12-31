package com.go.rc.core.crypto

import kotlin.time.TimeSource

/**
 * 被控端记录口令失败并锁定（docs/03 §7）：按来源（主控端身份公钥）锁定见 [LockoutPolicy]，所有来源合计的见 [GlobalLockoutPolicy]。
 *
 * 只在内存里，重启清零：锁定用于拖慢在线猜测。不是线程安全的，调用方负责串行化。
 */
class LockoutTracker(
    private val policy: LockoutPolicy = LockoutPolicy(),
    private val global: GlobalLockoutPolicy = GlobalLockoutPolicy(),
    private val nowMillis: () -> Long = monotonicMillis(),
) {
    private class Entry(
        var failures: Int,
        var lockedUntilMillis: Long,
    )

    private val entries = mutableMapOf<String, Entry>()

    /** 最近的失败发生在什么时候，不分来源。 */
    private val recentFailures = ArrayDeque<Long>()
    private var pausedUntilMillis = 0L
    private var pauses = 0

    /** 该来源还要锁定的秒数（向上取整），已经算上全局的暂停；0 表示可以尝试。 */
    fun remainingLockSeconds(source: ByteArray): Int =
        maxOf(secondsUntil(entries[source.toKey()]?.lockedUntilMillis ?: 0), remainingPauseSeconds())

    /** 所有来源的口令认证还要暂停多少秒；0 表示没有暂停。 */
    fun remainingPauseSeconds(): Int = secondsUntil(pausedUntilMillis)

    private fun secondsUntil(millis: Long): Int {
        val remaining = millis - nowMillis()
        return if (remaining <= 0) 0 else ((remaining + 999) / 1000).toInt()
    }

    /**
     * 一次尝试确定失败了，计入全局。返回 true 表示从现在起暂停口令认证。与 [recordFailure] 分开：那边在知道结果之前就先记上，
     * 这边要等结果，否则刚好第 20 次输对的人也会触发暂停。
     */
    fun recordGlobalFailure(): Boolean {
        val now = nowMillis()
        recentFailures.addLast(now)
        while (recentFailures.first() < now - global.windowSeconds * 1000L) recentFailures.removeFirst()
        if (recentFailures.size < global.maxFailures) return false
        recentFailures.clear()
        pauses = if (pauses > 0 && now - pausedUntilMillis < global.calmSeconds * 1000L) pauses + 1 else 1
        pausedUntilMillis = now + global.pauseSeconds(pauses) * 1000L
        return true
    }

    /** 记一次失败；达到阈值后开始锁定，之后每次翻倍。 */
    fun recordFailure(source: ByteArray) {
        if (entries.size >= MAX_ENTRIES) prune()
        val entry = entries.getOrPut(source.toKey()) { Entry(0, 0) }
        entry.failures += 1
        val seconds = policy.lockSecondsAfter(entry.failures)
        if (seconds > 0) entry.lockedUntilMillis = nowMillis() + seconds * 1000L
    }

    /** 认证成功：清零该来源的失败次数。 */
    fun recordSuccess(source: ByteArray) {
        entries.remove(source.toKey())
    }

    // 攻击者可以不停更换公钥：表的大小有上限，超过时丢掉已经不在锁定期的来源。
    private fun prune() {
        val now = nowMillis()
        entries.entries.removeAll { it.value.lockedUntilMillis <= now }
        if (entries.size >= MAX_ENTRIES) entries.clear()
    }

    private fun ByteArray.toKey(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private companion object {
        const val MAX_ENTRIES = 1024

        fun monotonicMillis(): () -> Long {
            val origin = TimeSource.Monotonic.markNow()
            return { origin.elapsedNow().inWholeMilliseconds }
        }
    }
}
