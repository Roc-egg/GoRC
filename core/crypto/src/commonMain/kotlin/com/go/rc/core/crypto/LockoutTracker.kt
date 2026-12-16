package com.go.rc.core.crypto

import kotlin.time.TimeSource

/**
 * 被控端按来源（主控端身份公钥）记录口令失败并锁定（docs/03 §7 单来源锁定，规则见 [LockoutPolicy]）。
 *
 * 只在内存里，重启清零：锁定用于拖慢在线猜测，真正的上限由服务端限速与临时密码轮换保证。
 * 不是线程安全的，调用方负责串行化。
 */
class LockoutTracker(
    private val policy: LockoutPolicy = LockoutPolicy(),
    private val nowMillis: () -> Long = monotonicMillis(),
) {
    private class Entry(
        var failures: Int,
        var lockedUntilMillis: Long,
    )

    private val entries = mutableMapOf<String, Entry>()

    /** 该来源还要锁定的秒数（向上取整）；0 表示可以尝试。 */
    fun remainingLockSeconds(source: ByteArray): Int {
        val entry = entries[source.toKey()] ?: return 0
        val remaining = entry.lockedUntilMillis - nowMillis()
        return if (remaining <= 0) 0 else ((remaining + 999) / 1000).toInt()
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
