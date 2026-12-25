package com.go.rc.core.session.link

import com.go.rc.core.protocol.IceServerConfig

/**
 * 走中继时在后台再试直连的节奏（ADR-033）。
 *
 * 需要自己再试，是因为原生引擎的 ICE（libjuice）在第一条路通了约 2 秒后就选定、不再检查别的候选，打洞慢一点就会整场
 * 会话都走中继。前几次间隔短，照顾“只是慢了一点”；之后越来越稀，双方都是对称 NAT 时基本不会通，不值得一直折腾。
 */
class DirectRetryTiming(
    /** 第 n 次尝试之前等多久；用完后一直用最后一个。 */
    private val delaysMillis: List<Long> = listOf(3_000, 10_000, 30_000, 60_000, 300_000),
    /** 一次尝试多久没有连上算失败。 */
    val attemptMillis: Long = 10_000,
) {
    /** 已经试过 [attempts] 次之后，下一次之前等多久。 */
    internal fun delayAfter(attempts: Int): Long = delaysMillis[attempts.coerceAtMost(delaysMillis.lastIndex)]
}

/** 只留 STUN：没有中继可用时还能连上，说明直连真的通了，也不占服务器的中继端口。 */
internal fun List<IceServerConfig>.withoutRelay(): List<IceServerConfig> =
    mapNotNull { server ->
        val urls = server.urls.filter { it.startsWith("stun:", ignoreCase = true) || it.startsWith("stuns:", ignoreCase = true) }
        if (urls.isEmpty()) null else IceServerConfig(urls)
    }
