package com.go.rc.core.signal

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * 广播扩展监听在哪里，以及双方证明自己的口令（ADR-031）。每次共享重新生成，只经共享钥匙串交给主应用：手机上别的应用也能连
 * 回环地址，没有口令的一律断开；主应用也要核对扩展的口令，免得扩展退出后端口被别的应用占去冒充。
 */
@Serializable
data class LocalLinkKeys(
    val port: Int,
    val serverToken: String,
    val clientToken: String,
)

/** 主应用与广播扩展之间的连接：一行一条文本消息。只走 127.0.0.1，不出本机。 */
class LocalLink internal constructor(
    private val socket: Socket,
) : AutoCloseable {
    private val input = socket.openReadChannel()
    private val output = socket.openWriteChannel(autoFlush = true)
    private val writing = Mutex()

    /** 对方关闭时正常结束；只能收集一次。 */
    val incoming: Flow<String> =
        flow {
            while (true) emit(input.readLine() ?: break)
        }

    /** [line] 不能含换行。 */
    suspend fun send(line: String) {
        writing.withLock { output.writeStringUtf8(line + "\n") }
    }

    /** 对方的第一行必须是 [token]；限时、限长，免得陌生连接一直占着或塞满内存。 */
    internal suspend fun expect(token: String) {
        val line = withTimeout(AUTH_TIMEOUT_MILLIS) { input.readLineStrict(MAX_TOKEN_LENGTH) }
        check(line != null && sameText(line, token)) { "对方不是本应用" }
    }

    override fun close() {
        socket.close()
    }

    /** 比较时间与内容无关。 */
    private fun sameText(
        a: String,
        b: String,
    ): Boolean = a.length == b.length && a.indices.fold(0) { difference, i -> difference or (a[i].code xor b[i].code) } == 0

    private companion object {
        const val AUTH_TIMEOUT_MILLIS = 3_000L
        const val MAX_TOKEN_LENGTH = 256L
    }
}

/** 主应用连到扩展；扩展没有在监听、或那个端口上不是扩展时抛出异常。 */
suspend fun connectLocalLink(keys: LocalLinkKeys): LocalLink {
    val selector = SelectorManager(Dispatchers.Default)
    try {
        val link = LocalLink(aSocket(selector).tcp().connect(InetSocketAddress(LOOPBACK, keys.port)))
        try {
            link.send(keys.clientToken)
            link.expect(keys.serverToken)
            return link
        } catch (e: Throwable) {
            link.close()
            throw e
        }
    } catch (e: Throwable) {
        selector.close()
        throw e
    }
}

/**
 * 扩展在系统分配的端口上监听，直到被取消。开始监听后先调用 [onListening]（把端口告诉主应用）；每条通过口令核对的连接交给
 * [onLink]，返回即关闭。
 */
suspend fun serveLocalLink(
    serverToken: String,
    clientToken: String,
    onListening: suspend (LocalLinkKeys) -> Unit,
    onLink: suspend (LocalLink) -> Unit,
) {
    val selector = SelectorManager(Dispatchers.Default)
    try {
        aSocket(selector).tcp().bind(InetSocketAddress(LOOPBACK, 0)).use { server ->
            onListening(LocalLinkKeys((server.localAddress as InetSocketAddress).port, serverToken, clientToken))
            coroutineScope {
                while (true) {
                    val link = LocalLink(server.accept())
                    launch {
                        try {
                            link.expect(clientToken)
                            link.send(serverToken)
                            onLink(link)
                        } catch (e: CancellationException) {
                            // 口令核对超时也是取消异常，只有整个监听被取消时才继续往外抛。
                            this@coroutineScope.coroutineContext[kotlinx.coroutines.Job]?.let { if (!it.isActive) throw e }
                        } catch (_: Exception) {
                            // 不是主应用，或主应用被挂起后系统收回了连接，等它重连。
                        } finally {
                            link.close()
                        }
                    }
                }
            }
        }
    } finally {
        selector.close()
    }
}

private const val LOOPBACK = "127.0.0.1"
