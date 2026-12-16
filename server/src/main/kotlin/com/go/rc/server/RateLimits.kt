package com.go.rc.server

import com.go.rc.core.model.DeviceId
import java.util.concurrent.ConcurrentHashMap

/**
 * 单个计数窗口：窗口从第一次请求开始计时，不与整秒/整分钟对齐，避免在边界前后连发两倍配额。
 * 不是线程安全的，只在单个连接的接收协程里使用。
 */
internal class FixedWindow(
    private val limit: Int,
    private val windowMillis: Long,
) {
    private var started = false
    private var windowStart = 0L
    private var count = 0

    fun tryAcquire(nowMillis: Long): Boolean {
        if (limit <= 0) return true
        if (isExpired(nowMillis)) {
            started = true
            windowStart = nowMillis
            count = 0
        }
        if (count >= limit) return false
        count++
        return true
    }

    fun isExpired(nowMillis: Long): Boolean = !started || nowMillis - windowStart >= windowMillis
}

/** 按键（如来源 IP）计数的窗口限流，线程安全；过期条目由 [purge] 定期清理。 */
internal class KeyedRateLimiter(
    private val limit: Int,
    private val windowMillis: Long,
) {
    private val windows = ConcurrentHashMap<String, FixedWindow>()

    fun tryAcquire(
        key: String,
        nowMillis: Long,
    ): Boolean {
        if (limit <= 0) return true
        val window = windows.computeIfAbsent(key) { FixedWindow(limit, windowMillis) }
        return synchronized(window) { window.tryAcquire(nowMillis) }
    }

    /** 清理已过期的窗口，防止来源 IP 等键无限增长；未过期的保留，否则等于提前重置了配额。 */
    fun purge(nowMillis: Long) {
        windows.entries.removeIf { (_, window) -> synchronized(window) { window.isExpired(nowMillis) } }
    }
}

/**
 * docs/03 §5.3 “指向同一目标设备的 connect 每分钟 30 次”的服务端近似。
 *
 * 服务器不解析 relay 负载（看不到 `connect`），所以把“来源→目标在 [RateLimitConfig.sessionIdleMillis] 内没有转发过”
 * 的一次转发视为一次新会话尝试，按目标设备计数：同一会话内后续的握手与 ICE 候选不再计数，
 * 而换不同来源设备轮番尝试仍受每目标每分钟的总量限制。被控端本地的锁定策略（docs/03 §7）是第二道防线。
 */
internal class NewSessionLimiter(
    private val config: RateLimitConfig,
) {
    private val perTarget = KeyedRateLimiter(config.newSessionsPerTargetPerMinute, MINUTE_MILLIS)
    private val lastRelay = ConcurrentHashMap<Pair<DeviceId, DeviceId>, Long>()

    fun tryAcquire(
        from: DeviceId,
        to: DeviceId,
        nowMillis: Long,
    ): Boolean {
        val pair = from to to
        val previous = lastRelay[pair]
        if (previous != null && nowMillis - previous < config.sessionIdleMillis) {
            lastRelay[pair] = nowMillis
            return true
        }
        if (!perTarget.tryAcquire(to.value, nowMillis)) return false
        lastRelay[pair] = nowMillis
        return true
    }

    fun purge(nowMillis: Long) {
        perTarget.purge(nowMillis)
        lastRelay.entries.removeIf { nowMillis - it.value >= config.sessionIdleMillis }
    }

    private companion object {
        const val MINUTE_MILLIS = 60_000L
    }
}
