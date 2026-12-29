package com.go.rc.core.signal

import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import com.go.rc.server.ServerConfig
import com.go.rc.server.gorcModule
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 信令端到端（docs/06 B2 闸门“两台设备互查在线，relay 消息往返”）：进程内启动真实的信令服务端，
 * 两个真实的 SignalClient 经 Ktor WebSocket 连接，验证客户端与服务端各自拼出的签名内容逐字节一致。
 *
 * 测试身份用 JDK 的 Ed25519（只在测试里替代 IdentityKeyStore，不依赖本机是否构建了原生引擎）。
 */
class SignalEndToEndTest {
    private lateinit var server: EmbeddedServer<*, *>
    private lateinit var scope: CoroutineScope
    private var port = 0
    private val databasePath = createTempDirectory("gorc-signal-e2e").resolve("devices.db").toString()

    @BeforeTest
    fun startServer() = serve(ServerConfig(databasePath = databasePath))

    private fun serve(config: ServerConfig) {
        server = embeddedServer(Netty, port = 0) { gorcModule(config) }.start(wait = false)
        port =
            runBlocking {
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // 失败时测试报告里能看到客户端日志（连接失败原因等）。
        com.go.rc.core.log.Log.minLevel = com.go.rc.core.log.LogLevel.DEBUG
        com.go.rc.core.log.Log
            .install(com.go.rc.core.log.ConsoleLogSink)
    }

    @AfterTest
    fun stopServer() {
        scope.cancel()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
    }

    @Test
    fun twoDevicesFindEachOtherAndRelayBothWays() =
        runBlocking {
            val alice = JdkIdentity()
            val bob = JdkIdentity()
            val aliceClient = client(alice)
            val bobClient = client(bob)
            val aliceId = online(aliceClient)
            val bobId = online(bobClient)
            assertTrue(aliceId != bobId, "两台设备应分到不同设备码")

            val presence = aliceClient.lookup(bobId)
            assertIs<LookupResult.Online>(presence, "对方在线时应查到在线")
            assertEquals(Base64Url.encode(bob.publicKey()), presence.publicKey, "presence 应返回对方登记的身份公钥")

            // relays 没有重放：先订阅再发送（UNDISPATCHED 让订阅在 async 返回前完成），否则消息可能在订阅前到达而丢失。
            val toBob = async(start = CoroutineStart.UNDISPATCHED) { bobClient.relays.first() }
            assertTrue(aliceClient.sendRelay(bobId, PeerMessage.Reject("s-1", RejectReason.BUSY)))
            val received = withTimeout(10_000) { toBob.await() }
            assertEquals(aliceId, received.from, "服务器应以已认证的发送方设备码填写 from")
            assertEquals(PeerMessage.Reject("s-1", RejectReason.BUSY), received.message)

            val toAlice = async(start = CoroutineStart.UNDISPATCHED) { aliceClient.relays.first() }
            assertTrue(bobClient.sendRelay(aliceId, PeerMessage.Reject("s-2", RejectReason.BUSY)))
            assertEquals(bobId, withTimeout(10_000) { toAlice.await() }.from)

            bobClient.stop()
            assertEquals(LookupResult.Offline, waitUntilOffline(aliceClient, bobId), "对方断开后应查到离线")
            aliceClient.stop()
        }

    @Test
    fun sameIdentityKeepsItsDeviceIdAcrossReconnects() =
        runBlocking {
            val identity = JdkIdentity()
            val first = client(identity)
            val firstId = online(first)
            first.stop()
            val second = client(identity, MemoryDeviceIdStore())
            assertEquals(firstId, online(second), "同一身份公钥重新登录应得到同一设备码")
            second.stop()
        }

    /**
     * macOS 上换了签名的新版本第一次读设备身份时，系统弹窗等用户允许读钥匙串，服务器等不到认证就先断开了（2026-12-28，
     * 从 0.3.1 更新到 0.3.2 之后一直停在“正在连接服务器”）。
     */
    @Test
    fun reconnectsWhenTheServerGaveUpWhileTheIdentityWasBeingRead() =
        runBlocking {
            stopServer()
            serve(ServerConfig(databasePath = databasePath, authTimeoutMillis = 1_000))
            val client = client(JdkIdentity(firstReadMillis = 2_500))
            online(client)
            client.stop()
        }

    private fun client(
        identity: IdentityKeyStore,
        store: DeviceIdStore = MemoryDeviceIdStore(),
    ): SignalClient =
        SignalClient(ktorSignalTransport(), identity, DevicePlatform.MACOS, "e2e", store, scope).also {
            it.start("ws://127.0.0.1:$port")
        }

    private suspend fun online(client: SignalClient): DeviceId =
        withTimeoutOrNull(15_000) { client.state.filterIsInstance<SignalState.Online>().first() }?.deviceId
            ?: fail("15 秒内没有上线，最后状态：${client.state.value}")

    private suspend fun waitUntilOffline(
        client: SignalClient,
        target: DeviceId,
    ): LookupResult =
        withTimeout(15_000) {
            var result: LookupResult
            do {
                result = client.lookup(target)
            } while (result is LookupResult.Online)
            result
        }

    private class JdkIdentity(
        private var firstReadMillis: Long = 0,
    ) : IdentityKeyStore {
        private val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        private val privateKey: PrivateKey = keyPair.private

        // X.509 SubjectPublicKeyInfo 的最后 32 字节即原始 Ed25519 公钥。
        override suspend fun publicKey(): ByteArray {
            delay(firstReadMillis)
            firstReadMillis = 0
            return keyPair.public.encoded
                .takeLast(32)
                .toByteArray()
        }

        override suspend fun sign(message: ByteArray): ByteArray =
            Signature.getInstance("Ed25519").run {
                initSign(privateKey)
                update(message)
                sign()
            }

        override suspend fun reset() = Unit
    }

    private class MemoryDeviceIdStore : DeviceIdStore {
        private val ids = mutableMapOf<String, DeviceId>()

        override suspend fun load(serverKey: String): DeviceId? = ids[serverKey]

        override suspend fun save(
            serverKey: String,
            deviceId: DeviceId,
        ) {
            ids[serverKey] = deviceId
        }
    }
}
