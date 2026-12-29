package com.go.rc.core.signal

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.log.Logger
import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.PublicMessage
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** 用户勾选的公共服务器。[acceptsConnections]：本机能不能被控；不能时不公布自己的信箱，只用来找别人。 */
data class PublicSignalConfig(
    val meeting: List<PublicMeetingServer>,
    val stun: List<PublicStunServer>,
    val acceptsConnections: Boolean,
)

/** 与一个牵线服务器的连接状态，设置页逐个显示。 */
sealed interface PublicLinkState {
    data object Connecting : PublicLinkState

    /** [roundTripMillis] 为一次请求与应答的往返。 */
    data class Online(
        val roundTripMillis: Long,
    ) : PublicLinkState

    /** 连不上或断开了，正在按退避重试。 */
    data object Offline : PublicLinkState
}

/**
 * 借用第三方公共 MQTT 服务器找到对方并交换握手消息（docs/03 §5.4、ADR-040），对上层与 [SignalClient] 等价。
 *
 * - 同时连着用户勾选的每一个服务器：两台设备只要有一个相同就能碰上。找人时每个都问，先应答的那个之后一直用，
 *   因为会话消息必须按顺序到达（docs/03 §6.3），同一条连接上才有保证。
 * - 服务器不可信：内容加密、发送方签名，见 [PublicAddressing]。它能做的只有不转发。
 * - 没有服务器替我们限流，自己限制应答与新连接的次数，免得知道设备码的人拿本机当放大器。
 * - 日志只记服务器的 id 与设备码（docs/05 §6）。
 */
class PublicSignalClient internal constructor(
    private val transport: BinaryTransport,
    private val crypto: CryptoProvider,
    private val identity: IdentityKeyStore,
    private val scope: CoroutineScope,
    private val config: PublicClientConfig = PublicClientConfig(),
    private val random: Random = Random.Default,
    private val time: TimeSource = TimeSource.Monotonic,
) : Rendezvous,
    AutoCloseable {
    /** 应用里用的构造：连接由本对象自己的 WebSocket 客户端建立，[close] 时关掉。 */
    constructor(
        crypto: CryptoProvider,
        identity: IdentityKeyStore,
        scope: CoroutineScope,
    ) : this(signalHttpClient(), crypto, identity, scope)

    private constructor(client: HttpClient, crypto: CryptoProvider, identity: IdentityKeyStore, scope: CoroutineScope) :
        this(KtorMqttTransport(client), crypto, identity, scope) {
        httpClient = client
    }

    private var httpClient: HttpClient? = null
    private val log = Logger("public")
    private val addressing = PublicAddressing(crypto)

    private val mutableState = MutableStateFlow<SignalState>(SignalState.Idle)
    override val state: StateFlow<SignalState> = mutableState.asStateFlow()

    private val mutableDeviceId = MutableStateFlow<DeviceId?>(null)
    override val deviceId: StateFlow<DeviceId?> = mutableDeviceId.asStateFlow()

    private val mutableRelays = MutableSharedFlow<IncomingRelay>(extraBufferCapacity = 64)
    override val relays: SharedFlow<IncomingRelay> = mutableRelays.asSharedFlow()

    private val mutableLinks = MutableStateFlow<Map<String, PublicLinkState>>(emptyMap())
    val links: StateFlow<Map<String, PublicLinkState>> = mutableLinks.asStateFlow()

    private val mutex = Mutex()
    private var job: Job? = null

    /** 当前这一轮的上下文；停止或改了勾选后换新的，旧协程手里的那份随之作废。 */
    private var run: Run? = null

    /** 每次开始与停止都加一：已经被停掉、还没退出的协程据此知道自己作废了。 */
    private var generation = 0

    /** 本机的随机收信地址，进程内不变：重连后对方仍然找得到我们。 */
    private val replyBox by lazy { addressing.randomMailbox() }

    fun start(signal: PublicSignalConfig) {
        stop()
        if (signal.meeting.isEmpty()) return
        val started = generation
        mutableState.value = SignalState.Connecting(1)
        mutableLinks.value = signal.meeting.associate { it.id to PublicLinkState.Connecting }
        job =
            scope.launch(Dispatchers.Default) {
                val publicKey =
                    try {
                        identity.publicKey()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.e(throwable = e) { "设备身份不可用，不连接公共服务器" }
                        mutableState.value = SignalState.Failed(SignalFailure.IdentityUnavailable)
                        return@launch
                    }
                val own = addressing.deviceIdOf(publicKey)
                val ownBox = if (signal.acceptsConnections) addressing.mailboxOf(own) else null
                val current = Run(own, publicKey, listOfNotNull(ownBox, replyBox), signal.stun.map { IceServerConfig(listOf(it.url)) })
                mutex.withLock {
                    if (started != generation) return@launch
                    run = current
                }
                mutableDeviceId.value = own
                signal.meeting.forEach { server -> launch { keepConnected(current, server) } }
            }
    }

    override fun stop() {
        generation += 1
        job?.cancel()
        job = null
        run = null
        mutableLinks.value = emptyMap()
        mutableDeviceId.value = null
        mutableState.value = SignalState.Idle
    }

    override fun close() {
        stop()
        httpClient?.close()
    }

    /**
     * 向每个连着的服务器问 [target] 在不在。公共服务器不知道谁在线，只能等对方自己应答，
     * 所以“不在线”与“两边没有选同一个服务器”分不清，都按超时返回。
     */
    override suspend fun lookup(target: DeviceId): LookupResult {
        val current = mutex.withLock { run } ?: return LookupResult.NotConnected
        if (current.online().isEmpty()) return LookupResult.NotConnected
        val box = withContext(Dispatchers.Default) { addressing.mailboxOf(target) }
        val requestId = Base64Url.encode(crypto.randomBytes(REQUEST_ID_BYTES))
        val query = Query(target, CompletableDeferred())
        mutex.withLock { current.queries[requestId] = query }
        try {
            val payload = addressing.seal(box, identity, current.publicKey, PublicMessage.Find(requestId, replyBox.toMessage()))
            val found =
                coroutineScope {
                    // QoS 0 可能丢，而且某个服务器这时也许正在重连：没有回音就再问。
                    val asking =
                        launch {
                            config.lookupRetryMillis.forEach { wait ->
                                delay(wait)
                                current.online().forEach { it.publish(box.topic, payload) }
                            }
                        }
                    withTimeoutOrNull(config.lookupTimeoutMillis) { query.answer.await() }.also { asking.cancel() }
                } ?: return LookupResult.TimedOut
            mutex.withLock { current.routes.put(target, PeerRoute(box, found.link, throughReplyBox = false)) }
            return LookupResult.Online(Base64Url.encode(found.publicKey))
        } finally {
            withContext(NonCancellable) { mutex.withLock { current.queries.remove(requestId) } }
        }
    }

    override suspend fun sendRelay(
        to: DeviceId,
        message: PeerMessage,
    ): Boolean {
        val (current, route) = mutex.withLock { run?.let { it to it.routes[to] } } ?: return false
        if (route == null) return false
        // 一直用找到对方的那个服务器，消息才不会乱序；它断了再换别的，断开的连接上不会再有消息插进来。
        val link = route.link.takeIf { it.online } ?: current.online().firstOrNull() ?: return false
        val reply = if (route.throughReplyBox) null else replyBox.toMessage()
        val payload = addressing.seal(route.box, identity, current.publicKey, PublicMessage.Relay(message, reply))
        require(payload.size <= MAX_MESSAGE_BYTES) { "对端消息超过 64 KiB" }
        return link.publish(route.box.topic, payload)
    }

    /**
     * 只为了让用户挑选：连上 [server]、量一次往返就断开，不公布任何信箱。连不上返回 null。
     */
    suspend fun probe(server: PublicMeetingServer): Long? {
        for (endpoint in server.endpoints) {
            val link = openLink(endpoint) ?: continue
            try {
                return link.roundTrip()
            } finally {
                withContext(NonCancellable) { link.close() }
            }
        }
        return null
    }

    private suspend fun keepConnected(
        current: Run,
        server: PublicMeetingServer,
    ) {
        val backoff = Backoff(config.backoffBaseMillis, config.backoffMaxMillis, random)
        var attempt = 0
        while (true) {
            attempt += 1
            setLink(current, server.id, if (attempt == 1) PublicLinkState.Connecting else PublicLinkState.Offline)
            val link = server.endpoints.firstNotNullOfOrNull { openLink(it) }
            if (link != null) {
                try {
                    if (serve(current, server, link)) attempt = 0
                } finally {
                    withContext(NonCancellable) {
                        link.online = false
                        mutex.withLock { current.links.remove(link) }
                        link.close()
                    }
                }
            }
            setLink(current, server.id, PublicLinkState.Offline)
            val wait = backoff.delayFor(attempt.coerceAtLeast(1))
            log.i { "公共服务器 ${server.id} 未连接，$wait ms 后重试" }
            delay(wait)
        }
    }

    /** 建立 WebSocket 并完成 MQTT 登录；失败返回 null。 */
    private suspend fun openLink(endpoint: String): Link? {
        val connection =
            try {
                withTimeoutOrNull(config.connectTimeoutMillis) { transport.connect(endpoint) } ?: return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.d { "连接公共服务器失败：${e::class.simpleName}" }
                return null
            }
        val link = Link(connection)
        var accepted = false
        try {
            // 编号随机、每次不同：同一编号重复登录会把前一个连接挤掉，也不让服务器认出是同一台设备。
            val clientId = Base64Url.encode(crypto.randomBytes(CLIENT_ID_BYTES)).filter { it.isLetterOrDigit() }
            accepted = link.connect(clientId)
            return link.takeIf { accepted }
        } finally {
            if (!accepted) withContext(NonCancellable) { link.close() }
        }
    }

    /** 订阅信箱并收消息，直到断开。返回是否成功上线过（用来把重连计数归零）。 */
    private suspend fun serve(
        current: Run,
        server: PublicMeetingServer,
        link: Link,
    ): Boolean {
        val roundTrip = link.subscribe(current.boxes.map { it.topic }) ?: return false
        link.online = true
        mutex.withLock { current.links.add(link) }
        setLink(current, server.id, PublicLinkState.Online(roundTrip))
        log.i { "已连上公共服务器 ${server.id}，设备码 ${current.own}" }
        coroutineScope {
            launch {
                while (true) {
                    delay(config.pingMillis)
                    if (!link.send(MqttEncoder.pingRequest())) break
                }
            }
            while (true) {
                // 对方不发消息时，心跳的应答也会按时到；超过两个周期什么都没有就是断了。
                val packet = link.next(config.pingMillis * 2) ?: break
                if (packet is MqttPacket.Publish) receive(current, link, packet)
            }
            coroutineContext.cancelChildren()
        }
        return true
    }

    private suspend fun receive(
        current: Run,
        link: Link,
        packet: MqttPacket.Publish,
    ) {
        val box = current.boxes.firstOrNull { it.topic == packet.topic } ?: return
        if (packet.payload.size > MAX_MESSAGE_BYTES) return
        val opened = addressing.open(box, packet.payload)
        // 解不开、签名不对的多半是别人乱发的，不逐条记日志，免得被刷满。
        if (opened == null || opened.sender == current.own) return
        when (val message = opened.message) {
            is PublicMessage.Find -> {
                val reply = Mailbox.of(message.reply) ?: return
                if (!current.finds.allow()) return
                mutex.withLock { current.routes.put(opened.sender, PeerRoute(reply, link, throughReplyBox = true)) }
                val found = addressing.seal(reply, identity, current.publicKey, PublicMessage.Found(message.requestId))
                link.publish(reply.topic, found)
            }

            is PublicMessage.Found -> {
                val query = mutex.withLock { current.queries[message.requestId] } ?: return
                if (query.target == opened.sender) query.answer.complete(Answer(opened.publicKey, link))
            }

            is PublicMessage.Relay -> {
                if (message.message is PeerMessage.Connect && !current.connects.allow()) {
                    log.w { "短时间内连接请求过多，忽略来自 ${opened.sender} 的请求" }
                    return
                }
                message.reply?.let(Mailbox::of)?.let { reply ->
                    mutex.withLock { current.routes.put(opened.sender, PeerRoute(reply, link, throughReplyBox = true)) }
                }
                mutableRelays.emit(IncomingRelay(opened.sender, message.message))
            }
        }
    }

    private fun setLink(
        current: Run,
        id: String,
        state: PublicLinkState,
    ) {
        if (run !== current) return
        mutableLinks.update { links -> if (id in links) links + (id to state) else links }
        val links = mutableLinks.value.values
        mutableState.value =
            when {
                links.any { it is PublicLinkState.Online } -> {
                    SignalState.Online(current.own, current.iceServers, (config.pingMillis / 1000).toInt())
                }

                links.any { it is PublicLinkState.Connecting } -> {
                    SignalState.Connecting(1)
                }

                else -> {
                    SignalState.WaitingToReconnect(1, config.backoffBaseMillis, SignalFailure.ConnectFailed)
                }
            }
    }

    /** 一次 [start] 到 [stop] 之间的状态；可变的部分都在 [mutex] 下访问。 */
    private inner class Run(
        val own: DeviceId,
        /** 读一次记住：桌面上每次读身份都要访问系统钥匙串。 */
        val publicKey: ByteArray,
        val boxes: List<Mailbox>,
        val iceServers: List<IceServerConfig>,
    ) {
        val links = mutableListOf<Link>()
        val queries = mutableMapOf<String, Query>()
        val routes = RecentRoutes()
        val finds = RateWindow(config.findsPerMinute, time)
        val connects = RateWindow(config.connectsPerMinute, time)

        suspend fun online(): List<Link> = mutex.withLock { links.filter { it.online } }
    }

    private class Query(
        val target: DeviceId,
        val answer: CompletableDeferred<Answer>,
    )

    private class Answer(
        val publicKey: ByteArray,
        val link: Link,
    )

    /** 发给某台设备时投到哪个信箱、走哪个服务器。 */
    private class PeerRoute(
        val box: Mailbox,
        val link: Link,
        /** 投的是对方给的收信地址：对方已经知道怎么找我们，不用再附上自己的。 */
        val throughReplyBox: Boolean,
    )

    /** 只记最近用到的若干台设备，不让陌生人的查询把内存占满。 */
    private class RecentRoutes {
        private val routes = LinkedHashMap<DeviceId, PeerRoute>()

        operator fun get(id: DeviceId): PeerRoute? = routes.remove(id)?.also { routes[id] = it }

        fun put(
            id: DeviceId,
            route: PeerRoute,
        ) {
            routes.remove(id)
            routes[id] = route
            if (routes.size > MAX_ROUTES) routes.remove(routes.keys.first())
        }
    }

    /** 一条已建立的连接上的 MQTT 收发。 */
    private inner class Link(
        private val connection: BinaryConnection,
    ) {
        private val packets = Channel<MqttPacket>(Channel.UNLIMITED)
        private val reader =
            scope.launch(Dispatchers.Default) {
                val decoder = MqttDecoder(MAX_PACKET_BYTES)
                try {
                    connection.incoming.collect { bytes -> decoder.feed(bytes).forEach { packets.send(it) } }
                    packets.close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.d { "公共服务器的连接中断：${e::class.simpleName}" }
                    packets.close()
                }
            }

        var online = false

        suspend fun connect(clientId: String): Boolean {
            if (!send(MqttEncoder.connect(clientId, keepAliveSeconds = (config.pingMillis * 3 / 1000).toInt()))) return false
            return (next(config.connectTimeoutMillis) as? MqttPacket.ConnAck)?.accepted == true
        }

        /** 订阅成功返回往返毫秒。 */
        suspend fun subscribe(topics: List<String>): Long? {
            val started = time.markNow()
            if (!send(MqttEncoder.subscribe(SUBSCRIBE_ID, topics))) return null
            val reply = await(config.connectTimeoutMillis) { it is MqttPacket.SubAck } as? MqttPacket.SubAck
            return if (reply?.accepted == true) started.elapsedMillis() else null
        }

        suspend fun roundTrip(): Long? {
            val started = time.markNow()
            if (!send(MqttEncoder.pingRequest())) return null
            return await(config.connectTimeoutMillis) { it is MqttPacket.PingResponse }?.let { started.elapsedMillis() }
        }

        suspend fun publish(
            topic: String,
            payload: ByteArray,
        ): Boolean = send(MqttEncoder.publish(topic, payload))

        suspend fun send(bytes: ByteArray): Boolean =
            try {
                withTimeout(config.connectTimeoutMillis) { connection.send(bytes) }
                true
            } catch (e: TimeoutCancellationException) {
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }

        /** 下一个报文；超时或断开返回 null。 */
        suspend fun next(timeoutMillis: Long): MqttPacket? = withTimeoutOrNull(timeoutMillis) { packets.receiveCatching().getOrNull() }

        private suspend fun await(
            timeoutMillis: Long,
            matches: (MqttPacket) -> Boolean,
        ): MqttPacket? =
            withTimeoutOrNull(timeoutMillis) {
                var packet = packets.receiveCatching().getOrNull()
                while (packet != null && !matches(packet)) packet = packets.receiveCatching().getOrNull()
                packet
            }

        suspend fun close() {
            send(MqttEncoder.disconnect())
            try {
                withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { connection.close() }
            } catch (_: Exception) {
            }
            reader.cancel()
        }
    }

    private companion object {
        const val REQUEST_ID_BYTES = 12
        const val CLIENT_ID_BYTES = 16
        const val SUBSCRIBE_ID = 1
        const val CLOSE_TIMEOUT_MILLIS = 1_000L

        /** 报文比消息多出主题名与报文头。 */
        const val MAX_PACKET_BYTES = MAX_MESSAGE_BYTES + 1024
        const val MAX_ROUTES = 64
    }
}

/** 超时、重连与限流；测试里改小。 */
internal data class PublicClientConfig(
    val connectTimeoutMillis: Long = 8_000,
    val lookupTimeoutMillis: Long = 8_000,
    /** 每次询问之前等多久；第一次立即问。 */
    val lookupRetryMillis: List<Long> = listOf(0, 1_500, 2_500),
    /** 家用路由器的映射闲置一分钟左右就会回收，间隔要短于它。 */
    val pingMillis: Long = 30_000,
    val backoffBaseMillis: Long = 2_000,
    val backoffMaxMillis: Long = 120_000,
    val findsPerMinute: Int = 60,
    /** 与信令服务器对“指向同一目标的 connect”的限制相同（docs/03 §5.3）。 */
    val connectsPerMinute: Int = 30,
)

/** 固定窗口计数：每分钟最多 [limit] 次。只在接收消息的协程里用，不同服务器的协程会并发，差一两次无妨。 */
internal class RateWindow(
    private val limit: Int,
    private val time: TimeSource,
) {
    private var started: TimeMark = time.markNow()
    private var count = 0

    fun allow(): Boolean {
        if (started.elapsedNow() >= WINDOW) {
            started = time.markNow()
            count = 0
        }
        count += 1
        return count <= limit
    }

    private companion object {
        val WINDOW = 60_000.milliseconds
    }
}

private fun TimeMark.elapsedMillis(): Long = elapsedNow().inWholeMilliseconds
