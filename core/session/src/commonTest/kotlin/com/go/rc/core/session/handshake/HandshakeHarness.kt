package com.go.rc.core.session.handshake

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.crypto.PasswordVerifier
import com.go.rc.core.crypto.Spake2Plus
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.PeerMessage
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.handshake.HandshakeFixtures.BUSY_RETRIES
import com.go.rc.core.session.handshake.HandshakeFixtures.BUSY_RETRY_DELAY_MILLIS
import com.go.rc.core.session.handshake.HandshakeFixtures.CONTROLLED_ID
import com.go.rc.core.session.handshake.HandshakeFixtures.CONTROLLER_ID
import com.go.rc.core.session.handshake.HandshakeFixtures.PASSWORD
import com.go.rc.core.storage.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** 握手测试的内存环境：两端经内存管道互发对端消息，可选择篡改主控端发出的下一条 Sealed。 */
internal class HandshakeEnv(
    val crypto: CryptoProvider,
    val scope: CoroutineScope,
    controllerIdentity: IdentityKeyStore,
    controlledIdentity: IdentityKeyStore,
    val controllerKey: ByteArray,
    val controlledKey: ByteArray,
) {
    val approvals = mutableListOf<ApprovalRequest>()

    /** 确认窗口里的选择；缺省为同意全部申请的权限、不信任对方。 */
    var answer: (ApprovalRequest) -> Approval? = { Approval(it.requested) }
    val trust = MemoryTrust()

    /** 用户关闭了“被控时需要我确认”。 */
    var skipApproval = false

    /** 设置后，被控端把接受了的会话交给另一个进程（ADR-032），返回对方应当重连的端口。 */
    var handOver: ((VerifiedPeer, Approval) -> Int?)? = null
    var tamperNextSealed = false
    var filesSupported = true

    /** 改写某一方发出的明文握手消息，模拟中间人或冒充者。 */
    var rewrite: (PeerMessage) -> PeerMessage = { it }
    private val toController = MutableSharedFlow<PeerEnvelope>(extraBufferCapacity = 64)
    private val toControlled = MutableSharedFlow<PeerEnvelope>(extraBufferCapacity = 64)

    private val controllerHub = PeerHub(MemoryTransport(CONTROLLER_ID, toController) { to, message -> deliver(to, message) }, scope)
    private val controlledHub = PeerHub(MemoryTransport(CONTROLLED_ID, toControlled) { to, message -> deliver(to, message) }, scope)
    private val record = Spake2Plus.register(crypto, PASSWORD.encodeToByteArray())

    /** 被控端设的固定密码（ADR-046）；null 为没有设。 */
    var permanentPassword: String? = null
        set(value) {
            field = value
            permanentRecord = value?.let { Spake2Plus.register(crypto, it.encodeToByteArray()) }
        }
    private var permanentRecord: PasswordVerifier? = null

    val endpoint =
        ControlledEndpoint(
            hub = controlledHub,
            crypto = crypto,
            local = LocalDevice(controlledIdentity, "被控端", DevicePlatform.MACOS) { CONTROLLED_ID },
            scope = scope,
            passwordVerifier = { record },
            permanentVerifier = { permanentRecord },
            approval = { request ->
                approvals += request
                answer(request)
            },
            trust = trust,
            skipApproval = { skipApproval },
            filesSupported = { filesSupported },
        )

    /** 交出会话的那个进程；与 [endpoint] 用同一个身份，启用后代替它接受连接。 */
    val handingOver =
        ControlledEndpoint(
            hub = controlledHub,
            crypto = crypto,
            local = LocalDevice(controlledIdentity, "被控端", DevicePlatform.IOS) { CONTROLLED_ID },
            scope = scope,
            passwordVerifier = { record },
            approval = { request ->
                approvals += request
                answer(request)
            },
            trust = trust,
            handOver = { peer, approval -> checkNotNull(handOver)(peer, approval) },
        )

    private val controller =
        ControllerHandshake(
            hub = controllerHub,
            crypto = crypto,
            local = LocalDevice(controllerIdentity, "主控端", DevicePlatform.WINDOWS) { CONTROLLER_ID },
            scope = scope,
        )

    /** 被控端在上一次握手失败后释放“忙”状态是异步的：遇到 busy 稍等重试。 */
    suspend fun connect(
        password: String?,
        requested: Set<SessionPermission> = setOf(SessionPermission.CONTROL_INPUT),
    ): HandshakeOutcome {
        repeat(BUSY_RETRIES) {
            val outcome = controller.connect(PeerAddress.Relay(CONTROLLED_ID), controlledKey, password, requested)
            if (outcome !is HandshakeOutcome.Failed || outcome.rejectReason != RejectReason.BUSY || outcome.movedTo != null) return outcome
            delay(BUSY_RETRY_DELAY_MILLIS)
        }
        error("被控端一直处于忙状态")
    }

    private suspend fun deliver(
        from: DeviceId,
        message: PeerMessage,
    ) {
        val delivered =
            if (from == CONTROLLER_ID && message is PeerMessage.Sealed && tamperNextSealed) {
                tamperNextSealed = false
                message.copy(ciphertext = flipFirstChar(message.ciphertext))
            } else {
                rewrite(message)
            }
        val target = if (from == CONTROLLER_ID) toControlled else toController
        target.emit(PeerEnvelope(PeerAddress.Relay(from), delivered))
    }

    private fun flipFirstChar(text: String): String = (if (text[0] == 'A') 'B' else 'A') + text.substring(1)
}

/** 内存里的信任关系；按公钥内容比较。 */
internal class MemoryTrust : TrustedControllers {
    val grants = mutableMapOf<List<Byte>, TrustGrant>()
    var canSave = true

    override suspend fun find(publicKey: ByteArray): TrustGrant? = grants[publicKey.toList()]

    override suspend fun remember(
        peer: VerifiedPeer,
        grant: TrustGrant,
    ): Boolean {
        if (canSave) grants[peer.publicKey.toList()] = grant
        return canSave
    }
}

private class MemoryTransport(
    private val self: DeviceId,
    override val incoming: Flow<PeerEnvelope>,
    private val route: suspend (DeviceId, PeerMessage) -> Unit,
) : PeerTransport {
    override suspend fun send(
        to: PeerAddress,
        message: PeerMessage,
    ): Boolean {
        route(self, message)
        return true
    }
}

internal class MemorySecretStore : SecretStore {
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

/**
 * 真实时间运行一次握手测试：两端身份私钥在内存替身里，不碰钥匙串中的真实条目。
 * 没有可用的密码学原语（未构建原生引擎）时跳过。
 */
internal fun realTimeHandshakeTest(body: suspend (HandshakeEnv) -> Unit) =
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
                // 身份私钥存在内存替身里，不碰钥匙串中的真实条目。
                val controllerIdentity = platformIdentityKeyStore(MemorySecretStore())
                val controlledIdentity = platformIdentityKeyStore(MemorySecretStore())
                val env =
                    HandshakeEnv(
                        crypto,
                        scope,
                        controllerIdentity,
                        controlledIdentity,
                        controllerIdentity.publicKey(),
                        controlledIdentity.publicKey(),
                    )
                env.endpoint.start()
                body(env)
            } finally {
                scope.cancel()
            }
        }
    }

internal object HandshakeFixtures {
    const val PASSWORD = "k7m2p9qx"
    val CONTROLLER_ID = DeviceId.fromBody("12345678")
    val CONTROLLED_ID = DeviceId.fromBody("87654321")
    const val BUSY_RETRIES = 50
    const val BUSY_RETRY_DELAY_MILLIS = 20L
}
