package com.go.rc.core.signal

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** 内存里的公共 MQTT 服务器：只会登录、订阅、转发，和真的一样谁都能连、谁都能订阅。 */
internal class FakeBrokers : BinaryTransport {
    private val mutex = Mutex()
    private val clients = mutableListOf<Client>()

    /** 经过服务器的每条消息（主题、内容），测试据此检查服务器看得到什么。 */
    val seen = mutableListOf<Pair<String, ByteArray>>()

    /** 连不上的地址。 */
    val down = mutableSetOf<String>()

    /** 为 true 的话丢掉下一条消息（QoS 0 本来就可能丢）。 */
    var dropNext = false

    override suspend fun connect(url: String): BinaryConnection {
        check(url !in down) { "连不上" }
        return Client(url).also { client -> mutex.withLock { clients += client } }
    }

    suspend fun publish(
        url: String,
        topic: String,
        payload: ByteArray,
    ) {
        val targets =
            mutex.withLock {
                seen += topic to payload
                if (dropNext) {
                    dropNext = false
                    return
                }
                clients.filter { it.url == url && topic in it.topics }
            }
        targets.forEach { it.outbox.trySend(MqttEncoder.publish(topic, payload)) }
    }

    /** 让 [url] 上的连接全部断开。 */
    suspend fun disconnectAll(url: String) {
        mutex.withLock { clients.filter { it.url == url }.also { clients.removeAll(it) } }.forEach { it.outbox.close() }
    }

    private inner class Client(
        val url: String,
    ) : BinaryConnection {
        val outbox = Channel<ByteArray>(Channel.UNLIMITED)
        val topics = mutableSetOf<String>()
        override val incoming: Flow<ByteArray> = outbox.consumeAsFlow()

        override suspend fun send(bytes: ByteArray) {
            // 测试里的报文都不跨帧：第一个字节是类型，跳过 1–4 字节的长度就是正文。
            var start = 1
            while (bytes[start].toInt() and 0x80 != 0) start++
            val body = bytes.copyOfRange(start + 1, bytes.size)
            when (bytes[0].toInt() and 0xF0) {
                0x10 -> {
                    outbox.send(byteArrayOf(0x20, 2, 0, 0))
                }

                0x80 -> {
                    var offset = 2
                    val added = mutableListOf<String>()
                    while (offset < body.size) {
                        val length = body[offset + 1].toInt()
                        added += body.decodeToString(offset + 2, offset + 2 + length)
                        offset += 3 + length
                    }
                    mutex.withLock { topics += added }
                    outbox.send(byteArrayOf(0x90.toByte(), (2 + added.size).toByte(), body[0], body[1]) + ByteArray(added.size))
                }

                0x30 -> {
                    val length = body[1].toInt()
                    publish(url, body.decodeToString(2, 2 + length), body.copyOfRange(2 + length, body.size))
                }

                0xC0 -> {
                    outbox.send(byteArrayOf(0xD0.toByte(), 0))
                }
            }
        }

        override suspend fun close() {
            mutex.withLock { clients -= this }
            outbox.close()
        }
    }
}

internal class MemorySecrets : SecretStore {
    private val values = mutableMapOf<String, ByteArray>()

    override suspend fun get(name: String): ByteArray? = values[name]?.copyOf()

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) {
        values[name] = value.copyOf()
    }

    override suspend fun delete(name: String) {
        values.remove(name)
    }
}

/** 用真实的密码学原语、真实时间跑；当前环境没有原语（没编译原生引擎）时跳过。 */
internal fun cryptoTest(body: suspend CoroutineScope.(CryptoProvider) -> Unit) =
    runTest {
        val crypto =
            try {
                platformCryptoProvider()
            } catch (e: Exception) {
                println("跳过：当前环境没有可用的密码学原语（${e::class.simpleName}）")
                return@runTest
            }
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                scope.body(crypto)
            } finally {
                scope.cancel()
            }
        }
    }
