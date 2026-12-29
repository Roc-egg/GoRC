package com.go.rc

import com.go.rc.core.log.Log
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.rtc.PeerConfig
import com.go.rc.core.rtc.PeerListener
import com.go.rc.core.rtc.PeerRole
import com.go.rc.core.rtc.PeerState
import com.go.rc.core.rtc.RtcEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * 从用户勾选的几个公共 STUN 里挑出能用而且最快的一个（ADR-040）。
 *
 * 原生端的 ICE 库每次只用一个 STUN，而且是随机挑的：不先量一遍，碰上连不通的那个就查不到公网地址，打洞必然失败。
 */
internal class StunSelector(
    private val measure: suspend (String) -> Long?,
) {
    /** 最近一次测量的往返毫秒；连不通的为 null，没有量过的不在里面。 */
    private val measured = MutableStateFlow<Map<String, Long?>>(emptyMap())

    suspend fun refresh(urls: List<String>) {
        if (urls.size < 2) return
        val results = coroutineScope { urls.map { url -> async { url to measure(url) } }.awaitAll() }
        measured.value = results.toMap()
        Log.i(LOG_TAG) { "公共 STUN：${results.count { it.second != null }}/${results.size} 个可用" }
    }

    /** [servers] 里只留最快的 STUN；还没有量过，或一个都不通时原样返回（多半是网络不通 UDP，留着也不碍事）。 */
    fun prefer(servers: List<IceServerConfig>): List<IceServerConfig> {
        val urls = servers.stunUrls()
        if (urls.size < 2) return servers
        val results = measured.value
        val best = urls.filter { results[it] != null }.minByOrNull { results.getValue(it) ?: Long.MAX_VALUE } ?: return servers
        return servers.mapNotNull { server ->
            val kept = server.urls.filter { !it.isStunUrl || it == best }
            if (kept.isEmpty()) null else server.copy(urls = kept)
        }
    }

    private companion object {
        const val LOG_TAG = "app"
    }
}

internal val String.isStunUrl: Boolean get() = startsWith("stun", ignoreCase = true)

internal fun List<IceServerConfig>.stunUrls(): List<String> = flatMap { server -> server.urls.filter { it.isStunUrl } }

/**
 * 问 [url] 本机的公网地址，返回用了多少毫秒；没有应答返回 null。借 WebRTC 收集候选的过程来问，六端都不用另写 UDP 收发：
 * 收到类型为 srflx 的候选就说明它应答了。
 */
internal suspend fun measureStun(
    engine: RtcEngine,
    url: String,
): Long? {
    val answered = CompletableDeferred<Unit>()
    val listener =
        object : PeerListener {
            override fun onLocalCandidate(
                candidate: String,
                mid: String,
            ) {
                if (" typ srflx" in candidate) answered.complete(Unit)
            }

            override fun onStateChanged(state: PeerState) = Unit

            override fun onPathChanged(path: ConnectionPath) = Unit
        }
    val peer =
        try {
            engine.createPeer(PeerConfig(listOf(IceServerConfig(listOf(url))), role = PeerRole.CONTROLLER), listener)
        } catch (e: Exception) {
            Log.w("app", e) { "无法检测 STUN" }
            return null
        }
    return try {
        val started = TimeSource.Monotonic.markNow()
        peer.createOffer()
        withTimeoutOrNull(STUN_TIMEOUT_MILLIS) { answered.await() }?.let { started.elapsedNow().inWholeMilliseconds }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } finally {
        peer.close()
    }
}

private const val STUN_TIMEOUT_MILLIS = 4_000L
