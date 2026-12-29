package com.go.rc.core.signal

import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.log.Logger
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.SignalMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** 单条信令消息上限（docs/03 §5.3）。 */
internal const val MAX_MESSAGE_BYTES = 64 * 1024

/**
 * 信令客户端（docs/02 §6.1、docs/03 §5）：连接 `wss://<服务器>/v1/signal`，用设备身份认证后保持在线，
 * 提供在线查询（[lookup]）与对端消息转发（[sendRelay]、[relays]）。
 *
 * - 认证：hello → challenge → auth（Ed25519 签名由 [identity] 完成，本类不接触私钥）→ welcome。
 * - 保活：按 welcome 下发的周期发 ping；超过 [SignalClientConfig.idleTimeoutHeartbeats] 个周期收不到任何消息即重连。
 * - 重连：指数退避加抖动，1 s 起、60 s 封顶；连上后计数归零。
 * - 日志不记录服务器地址与消息内容（docs/05 §6），只记状态、错误码与设备码。
 */
@OptIn(ExperimentalAtomicApi::class)
class SignalClient(
    private val transport: SignalTransport,
    private val identity: IdentityKeyStore,
    private val platform: DevicePlatform,
    private val appVersion: String,
    private val deviceIdStore: DeviceIdStore,
    private val scope: CoroutineScope,
    private val config: SignalClientConfig = SignalClientConfig(),
    private val random: Random = Random.Default,
    private val nowMillis: () -> Long = ::currentTimeMillis,
) : Rendezvous {
    private val log = Logger("signal")

    private val mutableState = MutableStateFlow<SignalState>(SignalState.Idle)

    /** 当前连接状态。 */
    override val state: StateFlow<SignalState> = mutableState.asStateFlow()

    private val mutableDeviceId = MutableStateFlow<DeviceId?>(null)

    /** 本机在当前服务器上的设备码：在线时为服务器分配的值，离线时为上次记住的值，未知为 null。 */
    override val deviceId: StateFlow<DeviceId?> = mutableDeviceId.asStateFlow()

    private val mutableRelays = MutableSharedFlow<IncomingRelay>(extraBufferCapacity = 64)

    /** 收到的对端消息；没有收集者时直接丢弃（对端会按超时重试）。 */
    override val relays: SharedFlow<IncomingRelay> = mutableRelays.asSharedFlow()

    private val mutableErrors = MutableSharedFlow<SignalMessage.Failure>(extraBufferCapacity = 16)

    /** 在线期间服务器返回的、不属于某次 [lookup] 的错误（如 relay 目标不在线、限流）。 */
    val errors: SharedFlow<SignalMessage.Failure> = mutableErrors.asSharedFlow()

    private val backoff = Backoff(config.backoffBaseMillis, config.backoffMaxMillis, random)
    private val active = AtomicReference<Session?>(null)
    private var job: Job? = null
    private var url: SignalUrl? = null

    /** 当前连接的服务器；未启动时为 null。 */
    val server: SignalUrl? get() = url

    /**
     * 连接 [serverAddress]（设置里的服务器根地址），已有连接先断开。地址不合法时进入 [SignalState.Failed]，不会重试。
     */
    fun start(serverAddress: String) {
        stop()
        when (val parsed = SignalUrl.parse(serverAddress)) {
            is SignalUrlResult.Invalid -> {
                log.w { "信令服务器地址不可用：${parsed.error}" }
                mutableState.value = SignalState.Failed(SignalFailure.InvalidUrl(parsed.error))
            }

            is SignalUrlResult.Valid -> {
                val target = parsed.url
                url = target
                job =
                    scope.launch {
                        mutableDeviceId.value = loadDeviceId(target)
                        runLoop(target)
                    }
            }
        }
    }

    /** 断开并停止重连。 */
    override fun stop() {
        job?.cancel()
        job = null
        url = null
        active.store(null)
        mutableDeviceId.value = null
        mutableState.value = SignalState.Idle
    }

    /**
     * 查询 [target] 是否在线。没有连上服务器时立即返回 [LookupResult.NotConnected]；
     * 服务器在 [SignalClientConfig.lookupTimeoutMillis] 内没回复时返回 [LookupResult.TimedOut]。
     */
    override suspend fun lookup(target: DeviceId): LookupResult {
        val session = active.load() ?: return LookupResult.NotConnected
        val requestId = newRequestId()
        val reply = session.register(requestId) ?: return LookupResult.NotConnected
        try {
            if (!session.trySend(SignalMessage.Lookup(requestId, target))) return LookupResult.NotConnected
            return withTimeoutOrNull(config.lookupTimeoutMillis) { reply.await() } ?: LookupResult.TimedOut
        } finally {
            withContext(NonCancellable) { session.unregister(requestId) }
        }
    }

    /**
     * 经服务器把 [message] 转给 [to]。没有连上服务器时返回 false；对方不在线由 [errors] 报告 `device_offline`。
     *
     * @throws IllegalArgumentException 消息编码后超过 64 KiB。
     */
    override suspend fun sendRelay(
        to: DeviceId,
        message: PeerMessage,
    ): Boolean {
        val session = active.load() ?: return false
        val payload = Base64Url.encode(ProtocolJson.encodeToString(PeerMessage.serializer(), message).encodeToByteArray())
        val text = encode(SignalMessage.Relay(to = to, payload = payload))
        require(text.encodeToByteArray().size <= MAX_MESSAGE_BYTES) { "relay 消息超过 64 KiB" }
        return session.trySendText(text)
    }

    private suspend fun runLoop(target: SignalUrl) {
        var attempt = 0
        while (true) {
            attempt += 1
            mutableState.value = SignalState.Connecting(attempt)
            val failure = runSession(target, onOnline = { attempt = 0 })
            if (!failure.retryable) {
                log.w { "信令连接失败，不再重试：$failure" }
                mutableState.value = SignalState.Failed(failure)
                return
            }
            val delayMillis = backoff.delayFor(attempt.coerceAtLeast(1))
            log.i { "信令连接断开（$failure），$delayMillis ms 后重连" }
            mutableState.value = SignalState.WaitingToReconnect(attempt.coerceAtLeast(1), delayMillis, failure)
            delay(delayMillis)
        }
    }

    /** 一次连接从建立到断开；总是以某个 [SignalFailure] 结束（正常运行时不会返回）。 */
    private suspend fun runSession(
        target: SignalUrl,
        onOnline: () -> Unit,
    ): SignalFailure {
        val connection =
            try {
                withTimeout(config.connectTimeoutMillis) { transport.connect(target.endpoint) }
            } catch (e: TimeoutCancellationException) {
                return SignalFailure.ConnectFailed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w { "连接信令服务器失败：${e::class.simpleName}" }
                return SignalFailure.ConnectFailed
            }
        val session = Session(connection)
        try {
            return coroutineScope {
                val inbox = Channel<SignalMessage>(Channel.UNLIMITED)
                launch {
                    try {
                        connection.incoming.collect { text -> decode(text)?.let { inbox.send(it) } }
                        inbox.close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        inbox.close(e)
                    }
                }
                val failure = converse(target, session, inbox, onOnline)
                // 心跳与读取协程随会话一起结束，coroutineScope 才能返回。
                coroutineContext.cancelChildren()
                failure
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w { "信令会话异常结束：${e::class.simpleName}" }
            return SignalFailure.ConnectionClosed
        } finally {
            withContext(NonCancellable) {
                active.compareAndSet(session, null)
                session.finish()
                try {
                    connection.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun CoroutineScope.converse(
        target: SignalUrl,
        session: Session,
        inbox: ReceiveChannel<SignalMessage>,
        onOnline: () -> Unit,
    ): SignalFailure {
        mutableState.value = SignalState.Authenticating
        val publicKey = identityCall { identity.publicKey() } ?: return SignalFailure.IdentityUnavailable
        if (publicKey.size != PUBLIC_KEY_SIZE) return SignalFailure.IdentityUnavailable
        val hello =
            SignalMessage.Hello(
                protocol = ProtocolVersion.CURRENT,
                publicKey = Base64Url.encode(publicKey),
                platform = platform,
                appVersion = appVersion,
                deviceId = loadDeviceId(target),
            )
        if (!session.trySend(hello)) return SignalFailure.ConnectionClosed

        val challenge =
            when (val reply = awaitHandshake(session, inbox)) {
                is Handshake.Message -> reply.message as? SignalMessage.Challenge ?: return SignalFailure.ProtocolViolation
                is Handshake.Ended -> return reply.failure
            }
        val nonce = Base64Url.decode(challenge.nonce)
        if (nonce == null || nonce.size != NONCE_SIZE) return SignalFailure.ProtocolViolation
        val signature =
            identityCall { identity.sign(signalAuthMessage(target.host, nonce, publicKey)) }
                ?: return SignalFailure.IdentityUnavailable
        if (!session.trySend(SignalMessage.Auth(Base64Url.encode(signature)))) return SignalFailure.ConnectionClosed

        val welcome =
            when (val reply = awaitHandshake(session, inbox)) {
                is Handshake.Message -> reply.message as? SignalMessage.Welcome ?: return SignalFailure.ProtocolViolation
                is Handshake.Ended -> return reply.failure
            }
        saveDeviceId(target, welcome.deviceId)
        val heartbeatSeconds = welcome.heartbeatSeconds.coerceIn(MIN_HEARTBEAT_SECONDS, MAX_HEARTBEAT_SECONDS)
        mutableDeviceId.value = welcome.deviceId
        active.store(session)
        mutableState.value = SignalState.Online(welcome.deviceId, welcome.iceServers, heartbeatSeconds)
        onOnline()
        log.i { "已连上信令服务器，设备码 ${welcome.deviceId}" }

        val heartbeatMillis = heartbeatSeconds * 1000L
        launch {
            while (true) {
                delay(heartbeatMillis)
                if (!session.trySend(SignalMessage.Ping(nowMillis()))) return@launch
            }
        }
        val idleTimeout = heartbeatMillis * config.idleTimeoutHeartbeats
        while (true) {
            val message =
                when (val received = receive(inbox, idleTimeout)) {
                    is Inbound.Message -> received.message
                    Inbound.Timeout -> return SignalFailure.HeartbeatTimeout
                    Inbound.Closed -> return SignalFailure.ConnectionClosed
                }
            when (message) {
                is SignalMessage.Presence -> {
                    val result = if (message.online) LookupResult.Online(message.publicKey) else LookupResult.Offline
                    session.complete(message.requestId, result)
                }

                is SignalMessage.Relay -> {
                    deliver(message)
                }

                is SignalMessage.Ping -> {
                    if (!session.trySend(SignalMessage.Pong(message.timestamp))) return SignalFailure.ConnectionClosed
                }

                is SignalMessage.Pong -> {
                    // 收到任何消息都已刷新空闲计时，pong 不需要额外处理。
                }

                is SignalMessage.Failure -> {
                    val requestId = message.requestId
                    val matched = requestId != null && session.complete(requestId, LookupResult.Failed(message.code))
                    if (!matched) {
                        log.w { "信令服务器返回错误：${message.code}" }
                        mutableErrors.emit(message)
                    }
                }

                else -> {
                    log.d { "在线期间忽略消息 ${message::class.simpleName}" }
                }
            }
        }
    }

    /** 等待认证阶段的下一条消息；顺带回应 ping，服务器报错或超时、断开时结束。 */
    private suspend fun awaitHandshake(
        session: Session,
        inbox: ReceiveChannel<SignalMessage>,
    ): Handshake {
        while (true) {
            val message =
                when (val received = receive(inbox, config.handshakeTimeoutMillis)) {
                    is Inbound.Message -> received.message
                    Inbound.Timeout -> return Handshake.Ended(SignalFailure.HandshakeTimeout)
                    Inbound.Closed -> return Handshake.Ended(SignalFailure.ConnectionClosed)
                }
            when (message) {
                is SignalMessage.Failure -> {
                    log.w { "信令服务器拒绝认证：${message.code}" }
                    return Handshake.Ended(SignalFailure.Rejected(message.code))
                }

                is SignalMessage.Ping -> {
                    if (!session.trySend(SignalMessage.Pong(message.timestamp))) {
                        return Handshake.Ended(SignalFailure.ConnectionClosed)
                    }
                }

                is SignalMessage.Pong -> {
                    // 收到任何消息都已刷新空闲计时，pong 不需要额外处理。
                }

                else -> {
                    return Handshake.Message(message)
                }
            }
        }
    }

    private suspend fun deliver(relay: SignalMessage.Relay) {
        val from = relay.from
        if (from == null) {
            log.w { "丢弃没有来源设备码的 relay" }
            return
        }
        val bytes = Base64Url.decode(relay.payload)
        val message =
            bytes?.let {
                try {
                    ProtocolJson.decodeFromString(PeerMessage.serializer(), it.decodeToString())
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        if (message == null) {
            log.w { "丢弃来自 $from 的无法解析的对端消息" }
            return
        }
        mutableRelays.emit(IncomingRelay(from, message))
    }

    private suspend fun receive(
        inbox: ReceiveChannel<SignalMessage>,
        timeoutMillis: Long,
    ): Inbound {
        val result = withTimeoutOrNull(timeoutMillis) { inbox.receiveCatching() } ?: return Inbound.Timeout
        return result.getOrNull()?.let { Inbound.Message(it) } ?: Inbound.Closed
    }

    private suspend fun <T> identityCall(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e(throwable = e) { "设备身份不可用，无法认证" }
            null
        }

    private suspend fun loadDeviceId(target: SignalUrl): DeviceId? =
        try {
            deviceIdStore.load(target.serverKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(throwable = e) { "读取已分配的设备码失败" }
            null
        }

    private suspend fun saveDeviceId(
        target: SignalUrl,
        deviceId: DeviceId,
    ) {
        try {
            deviceIdStore.save(target.serverKey, deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(throwable = e) { "保存设备码失败" }
        }
    }

    private fun decode(text: String): SignalMessage? =
        try {
            ProtocolJson.decodeFromString(SignalMessage.serializer(), text)
        } catch (_: SerializationException) {
            // 同一主版本内对方可能新增了消息类型（docs/03 §2）：记录后忽略。
            log.d { "忽略无法识别的信令消息" }
            null
        } catch (_: IllegalArgumentException) {
            log.d { "忽略无法识别的信令消息" }
            null
        }

    private fun encode(message: SignalMessage): String = ProtocolJson.encodeToString(SignalMessage.serializer(), message)

    private fun newRequestId(): String = random.nextLong().toULong().toString(RADIX)

    /** 一条已建立的连接及其上未完成的查询；连接结束时所有查询以 [LookupResult.NotConnected] 结束。 */
    private inner class Session(
        private val connection: SignalConnection,
    ) {
        private val mutex = Mutex()
        private val pending = mutableMapOf<String, CompletableDeferred<LookupResult>>()
        private var finished = false

        suspend fun trySend(message: SignalMessage): Boolean = trySendText(encode(message))

        suspend fun trySendText(text: String): Boolean =
            try {
                connection.send(text)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }

        suspend fun register(requestId: String): CompletableDeferred<LookupResult>? =
            mutex.withLock {
                if (finished) null else CompletableDeferred<LookupResult>().also { pending[requestId] = it }
            }

        suspend fun unregister(requestId: String) {
            mutex.withLock { pending.remove(requestId) }
        }

        /** 返回是否有对应的查询在等待。 */
        suspend fun complete(
            requestId: String,
            result: LookupResult,
        ): Boolean = mutex.withLock { pending.remove(requestId) }?.complete(result) ?: false

        suspend fun finish() {
            val waiting =
                mutex.withLock {
                    finished = true
                    pending.values.toList().also { pending.clear() }
                }
            waiting.forEach { it.complete(LookupResult.NotConnected) }
        }
    }

    private sealed interface Inbound {
        data class Message(
            val message: SignalMessage,
        ) : Inbound

        data object Timeout : Inbound

        data object Closed : Inbound
    }

    private sealed interface Handshake {
        data class Message(
            val message: SignalMessage,
        ) : Handshake

        data class Ended(
            val failure: SignalFailure,
        ) : Handshake
    }

    private companion object {
        /** 服务器下发的心跳周期不可信时的上下限（秒）。 */
        const val MIN_HEARTBEAT_SECONDS = 5
        const val MAX_HEARTBEAT_SECONDS = 300
        const val RADIX = 16
    }
}

/** 重连退避：第 n 次等待 min(上限, 基数 × 2^(n-1))，再在其后半段随机取值，避免大量客户端同时重连；不低于基数。 */
internal class Backoff(
    private val baseMillis: Long,
    private val maxMillis: Long,
    private val random: Random,
) {
    fun delayFor(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 20)
        val capped = (baseMillis shl exponent).coerceAtMost(maxMillis)
        val half = capped / 2
        return (half + random.nextLong(half + 1)).coerceAtLeast(baseMillis)
    }
}

@OptIn(ExperimentalTime::class)
private fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()
