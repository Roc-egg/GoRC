package com.go.rc.core.session.handshake

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.SignalConnection
import com.go.rc.core.signal.SignalTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** 主控端局域网建连的重试规则（docs/03 §10）：报错重试，超时不重试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LanConnectRetryTest {
    private val target = LanAddress("192.168.1.20")

    @Test
    fun retriesAfterTransientFailure() =
        runTest {
            var attempts = 0
            val transport =
                SignalTransport {
                    attempts++
                    if (attempts < 3) throw IllegalStateException("主机不可达")
                    HelloConnection()
                }
            val lan = LanPeerTransport(transport, hello = { null }, scope = backgroundScope)

            assertIs<LanOpenResult.Opened>(lan.open(target))
            assertEquals(3, attempts)
        }

    @Test
    fun givesUpAfterConfiguredAttempts() =
        runTest {
            var attempts = 0
            val transport =
                SignalTransport {
                    attempts++
                    throw IllegalStateException("拒绝连接")
                }
            val lan = LanPeerTransport(transport, hello = { null }, scope = backgroundScope)

            assertEquals(LanOpenResult.Unreachable, lan.open(target))
            assertEquals(3, attempts)
            assertEquals(1_000, currentTime, "对方没开应用时应很快报错，只多等两次间隔")
        }

    @Test
    fun doesNotRetryAfterTimeout() =
        runTest {
            var attempts = 0
            val transport =
                SignalTransport {
                    attempts++
                    awaitCancellation()
                }
            val lan = LanPeerTransport(transport, hello = { null }, scope = backgroundScope)

            assertEquals(LanOpenResult.Unreachable, lan.open(target))
            assertEquals(1, attempts)
            assertEquals(5_000, currentTime, "地址不在本网段时不应成倍地等")
        }

    /** 连上后立即发 `lan-hello`，之后保持打开。 */
    private class HelloConnection : SignalConnection {
        override val incoming: Flow<String> =
            flow {
                val hello = LanMessage.Hello(ProtocolVersion.CURRENT, "key", "被控端", DevicePlatform.MACOS)
                emit(ProtocolJson.encodeToString(LanMessage.serializer(), hello))
                awaitCancellation()
            }

        override suspend fun send(text: String) = Unit

        override suspend fun close() = Unit
    }
}
