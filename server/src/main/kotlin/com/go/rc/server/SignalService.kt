package com.go.rc.server

import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.SignalErrorCode
import com.go.rc.core.protocol.SignalMessage
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * `/v1/signal` 的实现（docs/03 §5）：认证、在线表、在线查询、消息转发、心跳与限流。
 *
 * 服务器不参与端到端加密：relay 负载原样转发、不解析，被攻破也只能造成拒绝服务（docs/02 §7.1）。
 */
internal class SignalService(
    private val config: ServerConfig,
    private val devices: DeviceRegistry,
    private val metrics: SignalMetrics,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private val log = LoggerFactory.getLogger(SignalService::class.java)
    private val sessions = ConcurrentHashMap<DeviceId, SignalSession>()
    private val helloLimiter = KeyedRateLimiter(config.limits.helloPerIpPerMinute, MINUTE_MILLIS)
    private val newSessionLimiter = NewSessionLimiter(config.limits)
    private val turn = TurnCredentials(config.turn)

    init {
        if (turn.misconfigured) log.warn("配置了 GORC_TURN_URLS 但没有 GORC_TURN_SECRET，不会下发 TURN 凭据")
    }

    /** 当前在线设备数（测试与压测观测用）。 */
    val onlineCount: Int get() = sessions.size

    /** 定期清理限流状态，防止按 IP、按设备对的条目无限增长。 */
    fun purge() {
        val now = clock()
        helloLimiter.purge(now)
        newSessionLimiter.purge(now)
    }

    /** 处理一个 WebSocket 连接直到它关闭。 */
    suspend fun handle(socket: DefaultWebSocketServerSession) {
        metrics.connections.incrementAndGet()
        try {
            serve(socket)
        } finally {
            metrics.connections.decrementAndGet()
        }
    }

    private suspend fun serve(socket: DefaultWebSocketServerSession) {
        val ip = clientIp(socket)
        if (!helloLimiter.tryAcquire(ip, clock())) {
            metrics.rateLimited("hello")
            log.info("来自 {} 的连接过于频繁，拒绝", maskIp(ip))
            socket.sendSignal(SignalMessage.Failure(SignalErrorCode.RATE_LIMITED, "连接过于频繁，请稍后再试"))
            socket.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "rate limited"))
            return
        }
        // HTTP/1.1 客户端必然带 Host 头；缺少时（如测试引擎）退回本机地址，签名照样只对本服务器有效。
        val request = socket.call.request
        val hostname = SignalAuth.hostnameFromHostHeader(request.headers[HttpHeaders.Host] ?: request.local.serverHost)
        val identity =
            withTimeoutOrNull(config.authTimeoutMillis) { authenticate(socket, hostname, ip) }
                ?: run {
                    metrics.authFailure("timeout")
                    log.info("来自 {} 的连接未在时限内完成认证", maskIp(ip))
                    socket.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "auth timeout"))
                    return
                }
        if (identity is AuthOutcome.Rejected) {
            metrics.authFailure(identity.reason)
            log.info("来自 {} 的认证失败：{}", maskIp(ip), identity.reason)
            socket.sendSignal(SignalMessage.Failure(identity.code, identity.message))
            socket.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "auth failed"))
            return
        }
        identity as AuthOutcome.Accepted
        runSession(socket, identity)
    }

    private sealed interface AuthOutcome {
        data class Accepted(
            val deviceId: DeviceId,
            val publicKey: ByteArray,
            val isNew: Boolean,
        ) : AuthOutcome

        data class Rejected(
            val code: SignalErrorCode,
            val reason: String,
            val message: String,
        ) : AuthOutcome
    }

    private suspend fun authenticate(
        socket: DefaultWebSocketServerSession,
        hostname: String,
        ip: String,
    ): AuthOutcome {
        val hello =
            receiveSignal(socket) as? SignalMessage.Hello
                ?: return AuthOutcome.Rejected(SignalErrorCode.BAD_REQUEST, "bad_hello", "第一条消息必须是 hello")
        if (hello.protocol != ProtocolVersion.CURRENT) {
            return AuthOutcome.Rejected(
                SignalErrorCode.PROTOCOL_UNSUPPORTED,
                "protocol",
                "服务器支持协议版本 ${ProtocolVersion.CURRENT}，客户端为 ${hello.protocol}",
            )
        }
        val publicKey = Base64Url.decodeOrNull(hello.publicKey)
        if (publicKey == null || publicKey.size != SignalAuth.PUBLIC_KEY_BYTES) {
            return AuthOutcome.Rejected(SignalErrorCode.BAD_REQUEST, "bad_key", "身份公钥必须是 32 字节 Ed25519 公钥")
        }
        val nonce = ByteArray(SignalAuth.NONCE_BYTES).also(random::nextBytes)
        socket.sendSignal(SignalMessage.Challenge(nonce = Base64Url.encode(nonce), serverTime = clock()))
        val auth =
            receiveSignal(socket) as? SignalMessage.Auth
                ?: return AuthOutcome.Rejected(SignalErrorCode.BAD_REQUEST, "bad_auth", "第二条消息必须是 auth")
        val signature = Base64Url.decodeOrNull(auth.signature)
        val message = SignalAuth.signedMessage(hostname, nonce, publicKey)
        if (signature == null || !SignalAuth.verify(publicKey, message, signature)) {
            return AuthOutcome.Rejected(SignalErrorCode.AUTH_FAILED, "signature", "身份签名验证失败")
        }
        val registration =
            withContext(Dispatchers.IO) {
                devices.register(publicKey, hello.platform, hello.appVersion, clock())
            }
        if (registration.isNew) metrics.registered()
        log.debug("设备 {} 认证成功（{}）", registration.deviceId, maskIp(ip))
        return AuthOutcome.Accepted(registration.deviceId, publicKey, registration.isNew)
    }

    private suspend fun runSession(
        socket: DefaultWebSocketServerSession,
        identity: AuthOutcome.Accepted,
    ) {
        val session = SignalSession(identity.deviceId, identity.publicKey, socket)
        socket.sendSignal(
            SignalMessage.Welcome(
                deviceId = identity.deviceId,
                iceServers = turn.iceServers(identity.deviceId, clock()),
                heartbeatSeconds = config.heartbeatSeconds,
            ),
        )
        // 同一设备在别处重新登录：旧连接让位，避免消息投递到已失效的连接。
        sessions.put(identity.deviceId, session)?.let { previous ->
            log.info("设备 {} 重新登录，关闭旧连接", identity.deviceId)
            previous.closeReplaced()
        }
        metrics.online.incrementAndGet()
        val writer = socket.launch { session.runWriter() }
        try {
            receiveLoop(socket, session)
        } finally {
            if (sessions.remove(identity.deviceId, session)) {
                withContext(Dispatchers.IO) { devices.touch(identity.deviceId, clock()) }
            }
            metrics.online.decrementAndGet()
            session.outbox.close()
            writer.cancel()
        }
    }

    private suspend fun receiveLoop(
        socket: DefaultWebSocketServerSession,
        session: SignalSession,
    ) {
        val idleMillis = config.heartbeatSeconds * 2_000L
        val lookups = FixedWindow(config.limits.lookupPerConnectionPerMinute, MINUTE_MILLIS)
        val relays = FixedWindow(config.limits.relayPerConnectionPerSecond, SECOND_MILLIS)
        while (true) {
            val frame =
                withTimeoutOrNull(idleMillis) { socket.incoming.receiveCatching() }
                    ?: run {
                        socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "idle timeout"))
                        return
                    }
            val received = frame.getOrNull() ?: return
            if (received !is Frame.Text) continue
            val message =
                when (val decoded = decode(received.readText())) {
                    is Decoded.Message -> {
                        decoded.message
                    }

                    Decoded.Unknown -> {
                        continue
                    }

                    is Decoded.Malformed -> {
                        session.offer(SignalMessage.Failure(SignalErrorCode.BAD_REQUEST, decoded.reason))
                        continue
                    }
                }
            handleMessage(session, message, lookups, relays)
        }
    }

    private suspend fun handleMessage(
        session: SignalSession,
        message: SignalMessage,
        lookups: FixedWindow,
        relays: FixedWindow,
    ) {
        when (message) {
            is SignalMessage.Lookup -> {
                if (!lookups.tryAcquire(clock())) {
                    metrics.rateLimited("lookup")
                    session.offer(SignalMessage.Failure(SignalErrorCode.RATE_LIMITED, "在线查询过于频繁", message.requestId))
                    return
                }
                val target = sessions[message.deviceId]
                session.offer(
                    SignalMessage.Presence(
                        requestId = message.requestId,
                        deviceId = message.deviceId,
                        online = target != null,
                        publicKey = target?.publicKey?.let(Base64Url::encode),
                    ),
                )
            }

            is SignalMessage.Relay -> {
                relay(session, message, relays)
            }

            is SignalMessage.Ping -> {
                session.offer(SignalMessage.Pong(message.timestamp))
            }

            is SignalMessage.Pong -> {
                // 客户端对服务器 ping 的回应；连接活跃由收到任意消息体现，无需处理。
            }

            else -> {
                // 已认证后再发 hello/auth，或客户端发了只该由服务器发的消息。
                session.offer(SignalMessage.Failure(SignalErrorCode.BAD_REQUEST, "认证后不接受该类型的消息"))
            }
        }
    }

    private fun relay(
        session: SignalSession,
        message: SignalMessage.Relay,
        relays: FixedWindow,
    ) {
        val to = message.to
        if (to == null || to == session.deviceId) {
            session.offer(SignalMessage.Failure(SignalErrorCode.BAD_REQUEST, "relay 必须指定其他设备作为 to"))
            return
        }
        val now = clock()
        if (!relays.tryAcquire(now)) {
            metrics.rateLimited("relay")
            session.offer(SignalMessage.Failure(SignalErrorCode.RATE_LIMITED, "转发过于频繁"))
            return
        }
        val payload = Base64Url.decodeOrNull(message.payload)
        if (payload == null) {
            session.offer(SignalMessage.Failure(SignalErrorCode.BAD_REQUEST, "payload 不是合法的 base64url"))
            return
        }
        if (payload.size > MAX_PAYLOAD_BYTES) {
            session.offer(SignalMessage.Failure(SignalErrorCode.PAYLOAD_TOO_LARGE, "payload 超过 64 KiB"))
            return
        }
        val target = sessions[to]
        if (target == null) {
            session.offer(SignalMessage.Failure(SignalErrorCode.DEVICE_OFFLINE, "设备 ${to.formatted()} 不在线"))
            return
        }
        if (!newSessionLimiter.tryAcquire(session.deviceId, to, now)) {
            metrics.rateLimited("new_session")
            session.offer(SignalMessage.Failure(SignalErrorCode.RATE_LIMITED, "对该设备的连接尝试过于频繁"))
            return
        }
        // 用已认证的设备码覆盖 from，客户端无法冒充别的设备（docs/03 §5.2）。
        if (!target.offer(SignalMessage.Relay(from = session.deviceId, payload = message.payload))) {
            session.offer(SignalMessage.Failure(SignalErrorCode.INTERNAL, "目标设备暂时无法接收消息"))
        }
    }

    private sealed interface Decoded {
        data class Message(
            val message: SignalMessage,
        ) : Decoded

        /** 同一主版本内新增的消息类型：记录后忽略（docs/03 §2）。 */
        data object Unknown : Decoded

        data class Malformed(
            val reason: String,
        ) : Decoded
    }

    private fun decode(text: String): Decoded {
        val type =
            try {
                ProtocolJson
                    .parseToJsonElement(text)
                    .jsonObject["type"]
                    ?.jsonPrimitive
                    ?.content
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: return Decoded.Malformed("消息不是带 type 字段的 JSON 对象")
        if (type !in KNOWN_TYPES) {
            metrics.message("unknown")
            log.debug("忽略未知信令消息类型")
            return Decoded.Unknown
        }
        metrics.message(type)
        return try {
            Decoded.Message(ProtocolJson.decodeFromString(SignalMessage.serializer(), text))
        } catch (_: SerializationException) {
            Decoded.Malformed("$type 消息字段不合法")
        } catch (_: IllegalArgumentException) {
            Decoded.Malformed("$type 消息字段不合法")
        }
    }

    /** 认证阶段的读取：只接受文本帧，解析失败视为 null（由调用方回 bad_request）。 */
    private suspend fun receiveSignal(socket: DefaultWebSocketServerSession): SignalMessage? {
        while (true) {
            val frame = socket.incoming.receiveCatching().getOrNull() ?: return null
            if (frame !is Frame.Text) continue
            return (decode(frame.readText()) as? Decoded.Message)?.message
        }
    }

    private fun clientIp(socket: DefaultWebSocketServerSession): String {
        val request = socket.call.request
        if (config.trustProxy) {
            request.headers["X-Forwarded-For"]
                ?.substringBefore(',')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        return request.origin.remoteAddress
    }

    companion object {
        /** relay 负载解码后的上限（docs/03 §5.3）。 */
        const val MAX_PAYLOAD_BYTES = 64 * 1024

        private const val SECOND_MILLIS = 1_000L
        private const val MINUTE_MILLIS = 60_000L

        /** 本版本认识的消息类型，取自 [SignalMessage] 的序列化描述，新增类型时自动同步。 */
        private val KNOWN_TYPES: Set<String> =
            SignalMessage
                .serializer()
                .descriptor
                .getElementDescriptor(1)
                .elementNames
                .toSet()
    }
}

/** 一个已认证的连接。发往它的消息都经 [outbox] 排队，由单独的写协程发出，转发方不会被慢连接阻塞。 */
internal class SignalSession(
    val deviceId: DeviceId,
    val publicKey: ByteArray,
    private val socket: DefaultWebSocketServerSession,
) {
    val outbox = Channel<String>(OUTBOX_CAPACITY)

    /** 入队；队列满（对方长期不读）或连接已关闭时返回 false。 */
    fun offer(message: SignalMessage): Boolean = outbox.trySend(ProtocolJson.encodeToString(SignalMessage.serializer(), message)).isSuccess

    suspend fun runWriter() {
        for (text in outbox) socket.send(Frame.Text(text))
    }

    suspend fun closeReplaced() {
        outbox.close()
        socket.close(CloseReason(CloseReason.Codes.NORMAL, "replaced by a new login"))
    }

    private companion object {
        const val OUTBOX_CAPACITY = 256
    }
}

/** 认证阶段直接发送（写协程尚未启动）。 */
internal suspend fun DefaultWebSocketServerSession.sendSignal(message: SignalMessage) {
    send(Frame.Text(ProtocolJson.encodeToString(SignalMessage.serializer(), message)))
}
