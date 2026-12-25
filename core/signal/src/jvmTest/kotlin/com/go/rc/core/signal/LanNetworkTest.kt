package com.go.rc.core.signal

import com.go.rc.core.model.DevicePlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 桌面的局域网直连（ADR-024）：真实的 Ktor CIO 服务端与 OkHttp 客户端在回环地址上收发，以及来源、频率限制。 */
class LanNetworkTest {
    @Test
    fun serverAcceptsLanConnectionsAndRelaysFrames() =
        runBlocking {
            val network = JvmLanNetwork()
            val client = ktorSignalTransport()
            try {
                val seen = CompletableDeferred<LanInbound>()
                // 端口 0：由系统分配，测试之间不冲突。
                val port =
                    network.startServer(0) { inbound ->
                        seen.complete(inbound)
                        inbound.connection.send("hello")
                        // 回显收到的每一帧，直到对方关闭。
                        inbound.connection.incoming.collect { inbound.connection.send("echo:$it") }
                    }
                assertTrue(port != null && port > 0, "应在系统分配的端口上监听")
                assertEquals(port, network.startServer(0) { }, "重复调用返回当前端口")

                val connection = client.connect(LanAddress("127.0.0.1", port).endpoint)
                val reader = async { connection.incoming.take(2).toList() }
                connection.send("ping")
                assertEquals(listOf("hello", "echo:ping"), withTimeout(5_000) { reader.await() })
                assertEquals("127.0.0.1", withTimeout(5_000) { seen.await() }.remoteHost)
                connection.close()
            } finally {
                client.close()
                network.close()
            }
        }

    /** 端口被别的程序占着时改用系统分配的端口，而且不能有没人接住的异常：在 Android 上那会让应用直接退出。 */
    @Test
    fun occupiedPortFallsBackWithoutUncaughtExceptions() =
        runBlocking {
            val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
            try {
                java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("0.0.0.0")).use { occupied ->
                    val server = LanSignalServer()
                    val port = server.start(occupied.localPort) { }
                    assertTrue(port != null && port != occupied.localPort, "应改用别的端口，实际 $port")
                    delay(300)
                    server.stop()
                }
                assertEquals(emptyList<Throwable>(), uncaught.toList())
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previous)
            }
        }

    @Test
    fun limiterAcceptsOnlyLocalSourcesAndThrottles() {
        var now = 0L
        val limiter = LanConnectionLimiter(perMinute = 3, maxConcurrent = 2, clock = { now })
        assertFalse(limiter.admit("8.8.8.8"), "公网来源不接受")
        assertTrue(limiter.admit("192.168.1.9"))
        assertTrue(limiter.admit("192.168.1.9"))
        assertFalse(limiter.admit("192.168.1.10"), "同时最多 2 条")
        limiter.release()
        assertTrue(limiter.admit("192.168.1.9"))
        limiter.release()
        assertFalse(limiter.admit("192.168.1.9"), "同一 IP 每分钟最多 3 次")
        assertTrue(limiter.admit("192.168.1.10"), "别的 IP 不受影响")
        limiter.release()
        limiter.release()
        now += 60_000
        assertTrue(limiter.admit("192.168.1.9"), "过了一分钟恢复")
    }

    /**
     * mDNS 发布与浏览走一遍：同一进程里发布的服务应能被浏览到。依赖本机有可用的局域网网卡与组播，
     * CI 的虚拟机不一定满足，所以只在本机运行（CI 环境变量存在时跳过）。
     */
    @Test
    fun advertisedServiceIsDiscovered() =
        runBlocking {
            if (System.getenv("CI") != null || lanInterfaceAddresses().isEmpty()) {
                println("跳过 mDNS 测试：CI 环境或没有可用的局域网网卡")
                return@runBlocking
            }
            val network = JvmLanNetwork()
            try {
                val fingerprint = "f00dfeedcafe0001"
                network.startBrowsing()
                network.advertise(LanAdvertisement(21999, "GoRC 测试", DevicePlatform.WINDOWS, fingerprint, null))
                val device = withTimeoutOrNull(15_000) { network.devices.first { list -> list.any { it.fingerprint == fingerprint } } }
                val found = device?.first { it.fingerprint == fingerprint }
                assertTrue(found != null, "15 秒内应发现本机发布的服务")
                assertEquals(21999, found.address.port)
                assertEquals(DevicePlatform.WINDOWS, found.platform)
                assertEquals("GoRC 测试", found.name)
            } finally {
                network.close()
            }
        }
}
