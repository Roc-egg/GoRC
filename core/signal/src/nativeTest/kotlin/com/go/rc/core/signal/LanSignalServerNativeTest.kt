package com.go.rc.core.signal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 直连信令在 Kotlin/Native 上也要能监听、升级成 WebSocket 并认出对方地址（iOS 广播扩展与鸿蒙，ADR-031）。 */
class LanSignalServerNativeTest {
    @Test
    fun acceptsWebSocketFromLocalNetwork() =
        runBlocking {
            withTimeout(20_000) {
                val server = LanSignalServer()
                val received = CompletableDeferred<Pair<String, String>>()
                val port =
                    assertNotNull(server.start(0) { received.complete(it.remoteHost to it.connection.incoming.first()) })
                val connection = ktorSignalTransport().connect("ws://127.0.0.1:$port${LanAddress.PATH}")
                connection.send("你好")
                assertEquals("127.0.0.1" to "你好", received.await())
                connection.close()
                server.stop()
            }
        }
}
