package com.go.rc.server.loadtest

import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.SignalMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.Url
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * 信令服务压测（docs/06 B2 闸门：1 万模拟连接）。
 *
 * 每个模拟设备用独立的 Ed25519 密钥完成 hello → challenge → auth → welcome；全部上线后各做一次 lookup
 * 和一次 relay（发给随机另一台在线设备），再保持在线、按心跳发 ping，最后汇总成功率与延迟分位数。
 *
 * 用法：./gradlew :server:loadTest -Pconnections=10000 -PholdSeconds=60 [-Purl=ws://127.0.0.1:21880/v1/signal]
 * 被测服务需设置 GORC_LIMIT_HELLO_PER_IP_PER_MINUTE=0，否则同一 IP 每分钟只能连 10 次。
 */
fun main(args: Array<String>) {
    val options = args.associate { it.substringBefore('=').removePrefix("--") to it.substringAfter('=', "") }
    val url = options["url"] ?: "ws://127.0.0.1:21880/v1/signal"
    val connections = options["connections"]?.toInt() ?: 10_000
    val rampConcurrency = options["ramp"]?.toInt() ?: 200
    val holdSeconds = options["hold"]?.toLong() ?: 60
    // 1 万个连接的逻辑不能挤在 runBlocking 的单线程事件循环里：CIO 的 IO 线程频繁跨线程恢复协程，单线程会被拖死。
    runBlocking(Dispatchers.Default) { LoadTest(url, connections, rampConcurrency, holdSeconds).run() }
}

private class LoadTest(
    private val url: String,
    private val connections: Int,
    private val rampConcurrency: Int,
    private val holdSeconds: Long,
) {
    private val hostname = Url(url).host.lowercase()
    private val authLatencies = ConcurrentLinkedQueue<Long>()
    private val lookupLatencies = ConcurrentLinkedQueue<Long>()
    private val failures = ConcurrentHashMap<String, AtomicInteger>()
    private val online = ConcurrentHashMap<Int, DeviceId>()
    private val relaysSent = AtomicInteger()
    private val relaysReceived = AtomicInteger()
    private val presenceOnline = AtomicInteger()
    private val allOnline = CompletableDeferred<List<DeviceId>>()
    private val authenticated = AtomicInteger()
    private val finished = AtomicInteger()
    private val retried = AtomicInteger()
    private val firstErrors = ConcurrentHashMap<String, AtomicInteger>()

    private val client =
        HttpClient(CIO) {
            install(WebSockets)
            engine {
                maxConnectionsCount = connections + 100
                endpoint.maxConnectionsPerRoute = connections + 100
                endpoint.connectTimeout = 30_000
            }
        }

    suspend fun run() {
        println("压测：$connections 个连接 → $url（并发建连 $rampConcurrency，保持 $holdSeconds 秒）")
        val keyGenerator = KeyPairGenerator.getInstance("Ed25519")
        val keys = List(connections) { keyGenerator.generateKeyPair() }
        val ramp = Semaphore(rampConcurrency)
        val started = System.nanoTime()
        kotlinx.coroutines.coroutineScope {
            // Ktor 客户端握手时会阻塞等待后台协程生成 nonce（跑在 Dispatchers.IO）。模拟设备放在独立的 IO 视图上，
            // 阻塞的握手线程不会挤占生成 nonce 的线程，否则并发握手数一多就会互相等死。
            val devices = Dispatchers.IO.limitedParallelism(rampConcurrency + 32)
            val jobs =
                keys.mapIndexed { index, keyPair ->
                    async(devices) {
                        device(
                            index,
                            keyPair.public.encoded
                                .takeLast(32)
                                .toByteArray(),
                            keyPair.private,
                            ramp,
                        )
                    }
                }
            // 所有设备要么上线、要么失败之后，才开始 lookup/relay 阶段。
            launch {
                while (authenticated.get() + failures.values.sumOf { it.get() } < connections) delay(100)
                val rampMillis = (System.nanoTime() - started) / 1_000_000
                println("建连完成：在线 ${online.size}/$connections，耗时 $rampMillis ms")
                allOnline.complete(online.values.toList())
            }
            jobs.awaitAll()
        }
        report((System.nanoTime() - started) / 1_000_000)
        client.close()
    }

    private suspend fun device(
        index: Int,
        publicKey: ByteArray,
        privateKey: PrivateKey,
        ramp: Semaphore,
    ) {
        // 与真实客户端一样：建连失败退避后重试（最多 3 次）；首次失败单独统计。
        var attempt = 0
        while (true) {
            attempt++
            var connected = false
            // 先拿到建连许可再打开连接：否则全部连接同时建好、排队等认证，排在后面的会被服务端 10 秒认证超时断开。
            ramp.acquire()
            var permitHeld = true
            val begin = System.nanoTime()
            try {
                client.webSocket(url) {
                    val deviceId = withTimeout(30_000) { authenticate(publicKey, privateKey) }
                    authLatencies += (System.nanoTime() - begin) / 1_000_000
                    ramp.release()
                    permitHeld = false
                    connected = true
                    if (attempt > 1) retried.incrementAndGet()
                    online[index] = deviceId
                    authenticated.incrementAndGet()
                    val everyone = allOnline.await()
                    exercise(deviceId, everyone)
                    hold()
                }
                break
            } catch (e: Exception) {
                if (permitHeld) {
                    ramp.release()
                    permitHeld = false
                }
                val key = "${e::class.simpleName}: ${e.message?.take(80)}"
                if (!connected && attempt == 1) firstErrors.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                if (connected || attempt >= 3) {
                    failures.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                    break
                }
                delay(1_000L * attempt + Random.nextLong(500))
            }
        }
        finished.incrementAndGet()
    }

    private suspend fun DefaultClientWebSocketSession.authenticate(
        publicKey: ByteArray,
        privateKey: PrivateKey,
    ): DeviceId {
        send(
            SignalMessage.Hello(
                protocol = ProtocolVersion.CURRENT,
                publicKey = encode(publicKey),
                platform = DevicePlatform.WINDOWS,
                appVersion = "loadtest",
            ),
        )
        val challenge = receive() as? SignalMessage.Challenge ?: error("未收到 challenge")
        val nonce = Base64.getUrlDecoder().decode(challenge.nonce)
        val message =
            ByteArrayOutputStream()
                .apply {
                    write("GoRC-signal-auth-v1".encodeToByteArray())
                    write(0)
                    write(hostname.encodeToByteArray())
                    write(0)
                    write(nonce)
                    write(publicKey)
                }.toByteArray()
        val signature =
            Signature.getInstance("Ed25519").run {
                initSign(privateKey)
                update(message)
                sign()
            }
        send(SignalMessage.Auth(encode(signature)))
        val welcome = receive() as? SignalMessage.Welcome ?: error("认证失败")
        return welcome.deviceId
    }

    /** 一次 lookup（测往返延迟）与一次 relay（发给随机另一台设备）。 */
    private suspend fun DefaultClientWebSocketSession.exercise(
        self: DeviceId,
        everyone: List<DeviceId>,
    ) {
        if (everyone.size < 2) return
        val target = generateSequence { everyone[Random.nextInt(everyone.size)] }.first { it != self }
        val begin = System.nanoTime()
        send(SignalMessage.Lookup("lookup", target))
        while (true) {
            when (val message = receive()) {
                is SignalMessage.Presence -> {
                    lookupLatencies += (System.nanoTime() - begin) / 1_000_000
                    if (message.online) presenceOnline.incrementAndGet()
                    break
                }

                is SignalMessage.Relay -> {
                    relaysReceived.incrementAndGet()
                }

                else -> {
                    // pong 等其他消息与本阶段无关。
                }
            }
        }
        send(SignalMessage.Relay(to = target, payload = encode(Random.nextBytes(256))))
        relaysSent.incrementAndGet()
    }

    /** 保持在线：按 25 秒心跳发 ping，统计收到的转发。 */
    private suspend fun DefaultClientWebSocketSession.hold() {
        val deadline = System.currentTimeMillis() + holdSeconds * 1000
        var nextPing = System.currentTimeMillis() + Random.nextLong(25_000)
        while (System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() >= nextPing) {
                send(SignalMessage.Ping(System.currentTimeMillis()))
                nextPing += 25_000
            }
            val message = withTimeoutOrNull(1_000) { receive() } ?: continue
            if (message is SignalMessage.Relay) relaysReceived.incrementAndGet()
        }
    }

    private fun report(totalMillis: Long) {
        println("==== 压测结果 ====")
        println(
            "连接：成功 ${online.size} / $connections（其中重试后成功 ${retried.get()}），最终失败 ${failures.values.sumOf {
                it.get()
            }} ${failures.mapValues {
                it.value
                    .get()
            }}",
        )
        println("首次建连失败：${firstErrors.values.sumOf { it.get() }} ${firstErrors.mapValues { it.value.get() }}")
        println("认证耗时（建连 + hello/challenge/auth/welcome，毫秒）：${percentiles(authLatencies)}")
        println("lookup 往返（毫秒）：${percentiles(lookupLatencies)}；目标在线 ${presenceOnline.get()}")
        println("relay：发出 ${relaysSent.get()}，收到 ${relaysReceived.get()}")
        println("总耗时：$totalMillis ms")
    }

    private fun percentiles(samples: Collection<Long>): String {
        if (samples.isEmpty()) return "无样本"
        val sorted = samples.sorted()

        fun at(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        return "p50=${at(0.50)} p95=${at(0.95)} p99=${at(0.99)} max=${sorted.last()}（n=${sorted.size}）"
    }

    private suspend fun DefaultClientWebSocketSession.send(message: SignalMessage) {
        send(Frame.Text(ProtocolJson.encodeToString(SignalMessage.serializer(), message)))
    }

    private suspend fun DefaultClientWebSocketSession.receive(): SignalMessage {
        while (true) {
            val frame = incoming.receive()
            if (frame is Frame.Text) return ProtocolJson.decodeFromString(SignalMessage.serializer(), frame.readText())
        }
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
