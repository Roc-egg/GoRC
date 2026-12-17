package com.go.rc

import com.go.rc.core.crypto.CryptoProvider
import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.crypto.platformCryptoProvider
import com.go.rc.core.crypto.platformIdentityKeyStore
import com.go.rc.core.engine.EngineException
import com.go.rc.core.engine.Engines
import com.go.rc.core.engine.GORC_ERR_NOT_SUPPORTED
import com.go.rc.core.engine.NativeEngine
import com.go.rc.core.log.ConsoleLogSink
import com.go.rc.core.log.Log
import com.go.rc.core.log.LogSink
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.ControlledEndpoint
import com.go.rc.core.session.handshake.ControllerHandshake
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.LocalDevice
import com.go.rc.core.session.handshake.PeerHub
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.link.LocalCapabilities
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.KtorSignalTransport
import com.go.rc.core.signal.LookupResult
import com.go.rc.core.signal.SignalClient
import com.go.rc.core.signal.SignalFailure
import com.go.rc.core.signal.SignalState
import com.go.rc.core.signal.ktorSignalTransport
import com.go.rc.core.storage.ProfileSecretStore
import com.go.rc.core.storage.RollingFileLogSink
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.AssignedDeviceIdRepository
import com.go.rc.data.RecentConnectionsRepository
import com.go.rc.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 原生引擎的加载结果，供设置页“关于”显示，也便于一眼看出安装包是否带上了引擎。 */
internal sealed interface EngineStatus {
    /** 浏览器没有原生引擎（传输走 RTCPeerConnection）。 */
    data object NotApplicable : EngineStatus

    data class Loaded(
        val version: String,
    ) : EngineStatus

    /** 安装包缺少引擎或版本不匹配：远程连接不可用。 */
    data object Unavailable : EngineStatus
}

/** 连接自检（设置 → 关于 → 网络诊断，docs/01 §8.5）的结果。 */
internal sealed interface SelfTestResult {
    data class Passed(
        val elapsedMillis: Int,
    ) : SelfTestResult

    /** [code] 为 engine.h 的 `GORC_ERR_*`；详细原因只写日志，界面按错误码显示本地化文案。 */
    data class Failed(
        val code: Int,
    ) : SelfTestResult
}

/** 信令连接的目标模式，由设置决定。 */
private sealed interface SignalMode {
    /** 设置尚未读完。 */
    data object Pending : SignalMode

    data object NotConfigured : SignalMode

    data object LanOnly : SignalMode

    /** 设备身份不可用，无法认证。 */
    data object NoIdentity : SignalMode

    data class Enabled(
        val address: String,
    ) : SignalMode
}

/**
 * 按运行环境装配的数据层：日志、原生引擎、文档存储、安全存储、设备身份、信令客户端与各仓库。
 * 每次 [App] 进入组合时创建一份，离开时 [close]。
 */
internal class AppServices(
    private val environment: AppEnvironment,
) {
    /** 有应用目录的平台写本地滚动日志（docs/02 §8）；浏览器不写文件。 */
    private val fileLog: RollingFileLogSink? = environment.directories?.let { RollingFileLogSink(it.logDir) }

    init {
        // 全局日志：控制台 + 滚动文件（docs/05 §6.1）。引擎日志经 core:engine 也汇到这里。
        Log.addSink(ConsoleLogSink)
        fileLog?.let(Log::addSink)
    }

    /** 仓库通过注入的 LogSink 写告警（便于测试），在应用里统一转给 [Log]。 */
    private val toLog = LogSink { record -> Log.log(record.level, record.tag, record.message, record.throwable) }

    private val engineLoad: Pair<NativeEngine?, EngineStatus> = loadEngine()
    private val nativeEngine: NativeEngine? = engineLoad.first
    val engine: EngineStatus = engineLoad.second

    private val documents = platformDocumentStore(environment.directories)
    private val secrets =
        platformSecretStore(environment.directories).let { store ->
            environment.profile?.let { ProfileSecretStore(store, it) } ?: store
        }

    val settings = SettingsRepository(documents, secrets, toLog)
    val recentConnections = RecentConnectionsRepository(documents, toLog)

    /** 信令连接、心跳与重连在这个作用域里运行，[close] 时取消。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 设备身份；平台实现不可用（安全存储故障、实现缺失）时为 null，此时不连接信令服务器，首页显示离线。 */
    private val identity: IdentityKeyStore? =
        try {
            platformIdentityKeyStore(secrets)
        } catch (e: Exception) {
            Log.e(LOG_TAG, e) { "设备身份不可用，不连接信令服务器" }
            null
        }

    private val transport: KtorSignalTransport? =
        identity?.let {
            try {
                ktorSignalTransport()
            } catch (e: Exception) {
                Log.e(LOG_TAG, e) { "无法创建信令传输" }
                null
            }
        }

    private val signal: SignalClient? =
        if (identity != null && transport != null) {
            SignalClient(
                transport = transport,
                identity = identity,
                platform = environment.platform,
                appVersion = BuildInfo.VERSION_NAME,
                deviceIdStore = AssignedDeviceIdRepository(documents, toLog),
                scope = scope,
            )
        } else {
            null
        }

    private val signalMode = MutableStateFlow<SignalMode>(SignalMode.Pending)

    /** 端到端加密握手的原语（docs/03 §3）；Web 端尚未实现、或原生引擎不可用时为 null，此时不能发起或接受连接。 */
    private val crypto: CryptoProvider? =
        try {
            platformCryptoProvider()
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "握手原语不可用，远程连接功能关闭" }
            null
        }

    /** WebRTC 传输（原生引擎）；Web 尚未实现、或引擎不可用时为 null，此时不能发起或接受连接。 */
    private val rtc: RtcEngine? =
        try {
            platformRtcEngine()
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "WebRTC 传输不可用，远程连接功能关闭" }
            null
        }

    /** 经信令 relay 收发握手与会话消息。 */
    private val hub: PeerHub? = signal?.let { PeerHub(SignalPeerTransport(it), scope) }

    private val localDevice: LocalDevice? =
        identity?.let { LocalDevice(it, environment.platform.defaultDeviceName(), environment.platform) { signal?.deviceId?.value } }

    private val controller: ControllerHandshake? =
        if (hub != null && crypto != null && localDevice != null) ControllerHandshake(hub, crypto, localDevice, scope) else null

    /** 首页的临时密码；本机不能被控（Web、V1.0 的鸿蒙）或原语不可用时为 null。 */
    private val password: TemporaryPassword? =
        if (crypto != null && environment.platform.capabilities.canShareScreen) TemporaryPassword(crypto, scope) else null

    private val approvals = ApprovalBridge()

    private val endpoint: ControlledEndpoint? =
        if (hub != null && crypto != null && localDevice != null && password != null && rtc != null) {
            ControlledEndpoint(hub, crypto, localDevice, scope, password::currentVerifier, approvals)
        } else {
            null
        }

    /** 当前临时密码（首页显示）。 */
    val temporaryPassword: StateFlow<String?> = password?.password ?: MutableStateFlow(null)

    /** 等待本机用户确认的连接请求（被控端确认窗口）。 */
    val pendingApproval: StateFlow<PendingApproval?> = approvals.pending

    /** 正在被控的会话（被控提示条）。 */
    val controlledSession: StateFlow<SecureSession?> = endpoint?.activeSession ?: MutableStateFlow(null)

    private val mutableControlledLink = MutableStateFlow<PeerLink?>(null)

    /** 被控会话的媒体连接（提示条据此提示屏幕录制授权）。 */
    val controlledLink: StateFlow<PeerLink?> = mutableControlledLink.asStateFlow()

    /** 本机能否发起加密连接（Web 端握手原语与传输接入前为 false）。 */
    val canConnect: Boolean get() = controller != null && rtc != null

    init {
        password?.refresh()
        endpoint?.let { controlled ->
            scope.launch {
                controlled.start()
                // 每次被控会话结束后更换临时密码（docs/03 §7）。
                controlled.sessionEnded.collect { password?.refresh() }
            }
            // 被控会话建立后立即建媒体连接：offer 在会话里排队，被控端开始采集推流。
            scope.launch {
                controlled.activeSession.collect { session ->
                    mutableControlledLink.value = session?.let(::openLink)
                }
            }
        }
    }

    /**
     * 在加密会话之上建立 WebRTC 连接（主控端在握手成功后调用，被控端自动调用）。
     * ICE 服务器取信令服务器下发的 STUN/TURN；创建失败时结束会话。
     */
    fun openLink(secure: SecureSession): PeerLink? {
        val engine = rtc ?: return null
        val iceServers = (signal?.state?.value as? SignalState.Online)?.iceServers.orEmpty()
        return try {
            PeerLink(
                secure,
                engine,
                iceServers,
                environment.rtcBindAddress,
                scope,
                local = LocalCapabilities(environment.platform, environment.displayRefreshRate),
                clipboard = environment.clipboard,
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "无法创建媒体连接" }
            scope.launch { secure.close("connection-failed") }
            null
        }
    }

    /** “刷新”临时密码：旧密码立即作废。 */
    fun refreshTemporaryPassword() {
        password?.refresh()
    }

    /**
     * 主控端握手（docs/01 §7.2）：[publicKey] 为 lookup 返回的对方身份公钥（base64url）。
     * 取消调用即放弃连接（会通知对方）。
     */
    suspend fun connect(
        target: DeviceId,
        publicKey: String,
        password: String,
        viewOnly: Boolean,
        onStage: (HandshakeStage) -> Unit,
    ): HandshakeOutcome {
        val handshake = controller ?: return HandshakeOutcome.Failed(CloseReason.PROTOCOL_ERROR)
        val key = decodePublicKey(publicKey) ?: return HandshakeOutcome.Failed(CloseReason.PROTOCOL_ERROR)
        val requested = if (viewOnly) setOf(SessionPermission.VIEW_SCREEN) else SessionPermission.ATTENDED_DEFAULT
        return withContext(Dispatchers.Default) { handshake.connect(target, key, password, requested, onStage) }
    }

    /** 首页显示的本机设备码与服务器连接状态。 */
    val localDeviceStatus: StateFlow<LocalDeviceStatus> =
        combine(signalMode, signal?.state ?: flowOf(SignalState.Idle), signal?.deviceId ?: flowOf(null), ::toLocalStatus)
            .stateIn(scope, SharingStarted.Eagerly, LocalDeviceStatus(deviceId = null, connection = ServerConnection.OFFLINE))

    /**
     * 按设置连接信令服务器：地址取设置里的 signalServer，空则用内置的 [BuildInfo.DEFAULT_SIGNAL_SERVER]（ADR-020）；
     * 两者都空或开启“仅局域网”时断开。设置没变时什么也不做。
     */
    fun applySignalSettings(settings: AppSettings) {
        val address = settings.signalServer.trim().ifEmpty { BuildInfo.DEFAULT_SIGNAL_SERVER.trim() }
        val mode =
            when {
                settings.lanOnly -> SignalMode.LanOnly
                address.isEmpty() -> SignalMode.NotConfigured
                signal == null -> SignalMode.NoIdentity
                else -> SignalMode.Enabled(address)
            }
        if (mode == signalMode.value) return
        signalMode.value = mode
        Log.i(LOG_TAG) { "信令模式：${mode::class.simpleName}" }
        if (mode is SignalMode.Enabled) signal?.start(mode.address) else signal?.stop()
    }

    /** 发起连接前查询对方是否在线（docs/01 §7.2 Resolving）。 */
    suspend fun lookup(target: DeviceId): LookupResult = signal?.lookup(target) ?: LookupResult.NotConnected

    fun close() {
        hub?.close()
        password?.close()
        signal?.stop()
        scope.cancel()
        transport?.close()
        fileLog?.let(Log::removeSink)
        Log.removeSink(ConsoleLogSink)
        fileLog?.close()
    }

    /**
     * 连接自检：引擎在 127.0.0.1 上建立一条 DTLS 加密的数据通道并回显一条消息，不访问网络。
     * 回环最长阻塞 10 秒，放在后台线程执行。
     */
    suspend fun runConnectionSelfTest(): SelfTestResult {
        val engine = nativeEngine ?: return SelfTestResult.Failed(GORC_ERR_NOT_SUPPORTED)
        return withContext(Dispatchers.Default) {
            try {
                SelfTestResult.Passed(engine.datachannelLoopback(timeoutMillis = 10_000))
            } catch (e: EngineException) {
                Log.w(LOG_TAG, e) { "连接自检失败" }
                SelfTestResult.Failed(e.code)
            }
        }
    }

    private fun loadEngine(): Pair<NativeEngine?, EngineStatus> =
        try {
            val loaded = Engines.load()
            if (loaded == null) {
                null to EngineStatus.NotApplicable
            } else {
                Log.i(LOG_TAG) { "原生引擎 ${loaded.version} 已加载" }
                loaded to EngineStatus.Loaded(loaded.version)
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, e) { "原生引擎不可用" }
            null to EngineStatus.Unavailable
        }

    private fun toLocalStatus(
        mode: SignalMode,
        state: SignalState,
        deviceId: DeviceId?,
    ): LocalDeviceStatus =
        when (mode) {
            SignalMode.Pending, SignalMode.NoIdentity -> {
                LocalDeviceStatus(deviceId = null, connection = ServerConnection.OFFLINE)
            }

            SignalMode.NotConfigured -> {
                LocalDeviceStatus(deviceId = null, connection = ServerConnection.NOT_CONFIGURED)
            }

            SignalMode.LanOnly -> {
                LocalDeviceStatus(deviceId = null, connection = ServerConnection.LAN_ONLY)
            }

            is SignalMode.Enabled -> {
                val connection =
                    when (state) {
                        SignalState.Idle, is SignalState.Connecting, SignalState.Authenticating -> {
                            ServerConnection.CONNECTING
                        }

                        is SignalState.Online -> {
                            ServerConnection.ONLINE
                        }

                        is SignalState.WaitingToReconnect -> {
                            ServerConnection.OFFLINE
                        }

                        is SignalState.Failed -> {
                            if (state.cause is SignalFailure.InvalidUrl) ServerConnection.INVALID_ADDRESS else ServerConnection.OFFLINE
                        }
                    }
                LocalDeviceStatus(deviceId, connection)
            }
        }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodePublicKey(text: String): ByteArray? =
        try {
            Base64.UrlSafe
                .withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                .decode(text)
                .takeIf { it.size == 32 }
        } catch (_: IllegalArgumentException) {
            null
        }

    private companion object {
        const val LOG_TAG = "app"
    }
}
