package com.go.rc.core.signal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 主应用与广播扩展之间的本机连接（ADR-031）。 */
class LocalLinkTest {
    private suspend fun CoroutineScope.serve(onLink: suspend (LocalLink) -> Unit): Pair<Job, LocalLinkKeys> {
        val listening = CompletableDeferred<LocalLinkKeys>()
        val job = launch { serveLocalLink("扩展口令", "应用口令", { listening.complete(it) }, onLink) }
        return job to listening.await()
    }

    @Test
    fun linesTravelBothWaysAndClosingEndsTheOtherSide() =
        runBlocking(Dispatchers.Default) {
            withTimeout(15_000) {
                val (server, keys) = serve { it.send("状态：${it.incoming.first()}") }
                connectLocalLink(keys).use { client ->
                    client.send("停止")
                    // 扩展处理完就关闭：主应用据此知道共享结束了。
                    assertEquals(listOf("状态：停止"), client.incoming.toList())
                }
                server.cancelAndJoin()
                assertTrue(runCatching { connectLocalLink(keys) }.isFailure, "停止监听后应当连不上")
            }
        }

    @Test
    fun strangersAreRefusedAndDoNotStopTheServer() =
        runBlocking(Dispatchers.Default) {
            withTimeout(15_000) {
                var served = 0
                val (server, keys) =
                    serve {
                        served++
                        it.send("好")
                    }
                assertTrue(runCatching { connectLocalLink(keys.copy(clientToken = "猜的")) }.isFailure, "口令不对应被断开")
                assertTrue(runCatching { connectLocalLink(keys.copy(serverToken = "别人")) }.isFailure, "对方报不出口令时不能继续")
                connectLocalLink(keys).use { assertEquals("好", it.incoming.first()) }
                assertTrue(served in 1..2, "口令不对的连接不应交给应用，实际 $served")
                server.cancelAndJoin()
            }
        }
}
