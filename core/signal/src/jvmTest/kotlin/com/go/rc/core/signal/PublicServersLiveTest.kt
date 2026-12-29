package com.go.rc.core.signal

import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 用列表里每一个真实的公共服务器走一遍找人与收发（不是自动化测试：依赖别人的服务器与本机网络）。增减服务器、发布之前手动跑：
 * `GORC_PUBLIC_SERVERS=1 ./gradlew :core:signal:jvmTest --tests '*PublicServersLiveTest*'`。
 *
 * 同一个服务器的两个地址各连一端：备用地址必须通向同一个服务，否则两台设备碰不上。
 */
class PublicServersLiveTest {
    @Test
    fun everyListedServerWorks() {
        if (System.getenv("GORC_PUBLIC_SERVERS") != "1") return
        val results =
            runBlocking(Dispatchers.Default) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    PublicServers.meeting
                        .flatMap { server ->
                            server.endpoints.map { host -> Triple(server, host, server.endpoints.first()) }
                        }.map { (server, host, guest) -> async { "${server.id} $host" to tryServer(scope, server, host, guest) } }
                        .awaitAll()
                } finally {
                    scope.cancel()
                }
            }
        results.forEach { (name, result) -> println("$name：$result") }
        for (server in PublicServers.meeting) {
            assertTrue(results.any { (name, result) -> name.startsWith(server.id) && result.startsWith("正常") }, "${server.id} 不可用")
        }
    }

    private suspend fun tryServer(
        scope: CoroutineScope,
        server: PublicMeetingServer,
        hostEndpoint: String,
        guestEndpoint: String,
    ): String {
        val crypto = platformCryptoProvider()
        val host = PublicSignalClient(crypto, platformIdentityKeyStore(MemorySecrets()), scope)
        val guest = PublicSignalClient(crypto, platformIdentityKeyStore(MemorySecrets()), scope)
        return try {
            host.start(PublicSignalConfig(listOf(server.copy(endpoints = listOf(hostEndpoint))), emptyList(), acceptsConnections = true))
            guest.start(PublicSignalConfig(listOf(server.copy(endpoints = listOf(guestEndpoint))), emptyList(), acceptsConnections = false))
            withTimeout(30_000) {
                val hostId = assertIs<SignalState.Online>(host.state.first { it is SignalState.Online }).deviceId
                val guestId = assertIs<SignalState.Online>(guest.state.first { it is SignalState.Online }).deviceId
                val started = System.nanoTime()
                assertIs<LookupResult.Online>(guest.lookup(hostId))
                val found = (System.nanoTime() - started) / 1_000_000
                val atHost = scope.async(start = CoroutineStart.UNDISPATCHED) { host.relays.first() }
                // 握手里最大的一条是装着 SDP 的，约十几 KB。
                val message = PeerMessage.Sealed("s", seq = 0, ciphertext = "A".repeat(16_000))
                assertTrue(guest.sendRelay(hostId, message))
                assertEquals(IncomingRelay(guestId, message), atHost.await())
                "正常，找到对方 $found ms，往返 ${guest.links.value[server.id]}"
            }
        } catch (e: Throwable) {
            "失败：${e::class.simpleName}"
        } finally {
            host.close()
            guest.close()
        }
    }
}
