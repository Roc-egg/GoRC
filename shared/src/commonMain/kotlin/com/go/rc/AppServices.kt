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
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.model.filesOnly
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.protocol.IceServerConfig
import com.go.rc.core.protocol.LanMessage
import com.go.rc.core.protocol.ProtocolVersion
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.rtc.RtcEngine
import com.go.rc.core.rtc.platformRtcEngine
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.ControlledEndpoint
import com.go.rc.core.session.handshake.ControllerHandshake
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.LanOpenResult
import com.go.rc.core.session.handshake.LanPeerTransport
import com.go.rc.core.session.handshake.LocalDevice
import com.go.rc.core.session.handshake.MultiPeerTransport
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.PeerHub
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.handshake.SessionRole
import com.go.rc.core.session.handshake.TrustGrant
import com.go.rc.core.session.link.LocalCapabilities
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.KtorSignalTransport
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanAdvertisement
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.LanNetwork
import com.go.rc.core.signal.LookupResult
import com.go.rc.core.signal.PublicMeetingServer
import com.go.rc.core.signal.PublicServers
import com.go.rc.core.signal.PublicSignalClient
import com.go.rc.core.signal.PublicSignalConfig
import com.go.rc.core.signal.PublicStunServer
import com.go.rc.core.signal.SignalClient
import com.go.rc.core.signal.SignalFailure
import com.go.rc.core.signal.SignalState
import com.go.rc.core.signal.SwitchingRendezvous
import com.go.rc.core.signal.ktorSignalTransport
import com.go.rc.core.signal.lanFingerprint
import com.go.rc.core.signal.platformHttpClient
import com.go.rc.core.signal.platformLanNetwork
import com.go.rc.core.storage.ProfileSecretStore
import com.go.rc.core.storage.RollingFileLogSink
import com.go.rc.core.storage.platformDocumentStore
import com.go.rc.core.storage.platformSecretStore
import com.go.rc.data.AssignedDeviceIdRepository
import com.go.rc.data.RecentConnectionsRepository
import com.go.rc.data.SettingsRepository
import com.go.rc.data.TrustedController
import com.go.rc.data.TrustedDevices
import com.go.rc.data.TrustedDevicesRepository
import com.go.rc.data.TrustedHost
import com.go.rc.ui.files.current
import com.go.rc.ui.remote.remoteCursorDrawing
import com.go.rc.ui.settings.PublicServerControls
import com.go.rc.update.AppVersion
import com.go.rc.update.DeployedVersion
import com.go.rc.update.GitHubReleases
import com.go.rc.update.HttpPackageDownloader
import com.go.rc.update.UpdateManager
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.privacy_default_text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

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

/** 主控端局域网直连的结果：连不上时调用方可以改经服务器重试。 */
internal sealed interface LanConnectResult {
    data object Unreachable : LanConnectResult

    class Done(
        val outcome: HandshakeOutcome,
    ) : LanConnectResult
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

    /** 用户勾选的公共服务器（ADR-040）。 */
    data class Public(
        val meeting: List<PublicMeetingServer>,
        val stun: List<PublicStunServer>,
    ) : SignalMode
}

/**
 * 按运行环境装配的数据层：日志、原生引擎、文档存储、安全存储、设备身份、信令客户端与各仓库。
 * 每次 [App] 进入组合时创建一份，离开时 [close]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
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

    private val documents = environment.documents ?: platformDocumentStore(environment.directories)
    private val secrets =
        platformSecretStore(environment.directories).let { store ->
            environment.profile?.let { ProfileSecretStore(store, it) } ?: store
        }

    val settings = SettingsRepository(documents, secrets, toLog)
    val recentConnections = RecentConnectionsRepository(documents, toLog)
    private val trust = TrustedDevicesRepository(documents, toLog)

    /** 信任关系的两个方向（docs/03 §6.4）：信任了本机的设备，与本机信任的设备。 */
    val trustedDevices: StateFlow<TrustedDevices> = trust.devices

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

    private val signalMode = MutableStateFlow<SignalMode>(SignalMode.Pending)

    /** 端到端加密握手的原语（docs/03 §3）；Web 端尚未实现、或原生引擎不可用时为 null，此时不能发起或接受连接。 */
    private val crypto: CryptoProvider? =
        try {
            platformCryptoProvider()
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "握手原语不可用，远程连接功能关闭" }
            null
        }

    /** 第三方公共服务器牵线（ADR-040）；要用握手原语加密消息，没有它时只能用自己的服务器。 */
    private val publicSignal: PublicSignalClient? =
        if (identity != null && transport != null && crypto != null) PublicSignalClient(crypto, identity, scope) else null

    private val serverSignal: SignalClient? =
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

    /** 跨网络找到对方的途径：自己的服务器或公共服务器，同一时间只用一种。 */
    private val signal: SwitchingRendezvous? = serverSignal?.let { SwitchingRendezvous(it, publicSignal, scope) }

    /** WebRTC 传输；原生引擎不可用、或浏览器的 WebRTC 被禁用时为 null，此时不能发起或接受连接。 */
    private val rtc: RtcEngine? =
        try {
            platformRtcEngine()
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "WebRTC 传输不可用，远程连接功能关闭" }
            null
        }

    /** 局域网发现与直连信令（ADR-024）：宿主提供的优先（Android），否则用平台默认实现；不支持的平台为 null。 */
    private val lanNetwork: LanNetwork? =
        identity?.let {
            try {
                environment.lanNetwork ?: platformLanNetwork()
            } catch (e: Exception) {
                Log.w(LOG_TAG, e) { "局域网直连不可用" }
                null
            }
        }

    /**
     * 局域网直连上的对端消息：被控端接受入站连接，主控端经 [transport] 建连。主控端出站直连只需要 WebSocket 客户端，
     * 没有局域网发现与监听实现的平台（移动端主控，B8）也能按地址直连；入站只在本机监听时才有（[lanHello] 否则为 null）。
     */
    private val lan: LanPeerTransport? =
        if (lanNetwork != null || (transport != null && identity != null)) LanPeerTransport(transport, ::lanHello, scope) else null

    /** 经信令 relay 与局域网直连收发握手与会话消息；两条路径的被控端共用同一个 [ControlledEndpoint]（忙碌状态、锁定）。 */
    private val hub: PeerHub? =
        if (signal != null || lan != null) PeerHub(MultiPeerTransport(signal?.let(::SignalPeerTransport), lan), scope) else null

    /** 发给对方显示的本机名称。 */
    private val deviceName: String = environment.deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: environment.platform.defaultDeviceName()

    private val localDevice: LocalDevice? =
        identity?.let { LocalDevice(it, deviceName, environment.platform) { signal?.deviceId?.value } }

    private val controller: ControllerHandshake? =
        if (hub != null && crypto != null && localDevice != null) ControllerHandshake(hub, crypto, localDevice, scope) else null

    /**
     * 本机现在能否被控：平台允许（docs/01 §4 的能力矩阵），而且本机引擎已经实现了屏幕采集——不支持的平台查询采集权限
     * 得到 null，首页不显示本机卡片（docs/06 §1：不留半成品入口），
     * 否则别人按设备码连过来、本机也点了允许，却永远等不到画面。
     */
    val canBeControlled: Boolean =
        environment.platform.capabilities.canShareScreen && rtc?.screenCapturePermission(request = false) != null

    /** 首页的临时密码；本机不能被控（Web、重签后没有带上共享钥匙串的旧版 iOS）或原语不可用时为 null。 */
    private val password: TemporaryPassword? =
        if (crypto != null && canBeControlled) TemporaryPassword(crypto, scope) else null

    /** 固定密码（ADR-046）；只有登录后不用人点就能被控的平台才有。 */
    private val permanentPassword: PermanentPassword? =
        if (crypto != null && canBeControlled && environment.platform.capabilities.canRunUnattended) {
            PermanentPassword(crypto, secrets, scope)
        } else {
            null
        }

    private val approvals = ApprovalBridge()

    /** 主应用已经接受、等着重连过来的主控端；只在 iOS 的广播扩展里用到。 */
    private val expected = ExpectedController()

    /** 正在等的主控端的身份公钥。 */
    val expectedController: StateFlow<String?> = expected.publicKey

    /** “被控时需要我确认”；设置读出来之前按“需要”处理。 */
    private val requireApproval = MutableStateFlow(true)

    /** 之后建立的连接只走中继；已经在进行的会话不变。 */
    private val relayOnly = MutableStateFlow(false)

    /** 用户自己的中继（设置里的“中继服务器”），从下一次连接起生效。 */
    private val ownRelay = MutableStateFlow<IceServerConfig?>(null)

    private val stunSelector = StunSelector { url -> rtc?.let { measureStun(it, url) } }

    private val endpoint: ControlledEndpoint? =
        if (hub != null && crypto != null && localDevice != null && password != null && rtc != null) {
            ControlledEndpoint(
                hub = hub,
                crypto = crypto,
                local = localDevice,
                scope = scope,
                passwordVerifier = password::currentVerifier,
                permanentVerifier = { permanentPassword?.currentVerifier() },
                approval = approvals,
                trust = ExpectingControllers(StoredTrustedControllers(trust), expected),
                skipApproval = { key -> expected.consume(encodePublicKey(key)) || !requireApproval.value },
                filesSupported = { environment.files != null },
                handOver =
                    environment.sharingProcess?.takeIf { it.handsOver }?.let { process ->
                        { peer, approval ->
                            process.handOver(
                                encodePublicKey(peer.publicKey),
                                approval.permissions,
                                relayed = peer.address is PeerAddress.Relay,
                            )
                        }
                    },
            )
        } else {
            null
        }

    /** 有没有设固定密码；本机不提供时为 null。 */
    val permanentPasswordSet: StateFlow<Boolean>? = permanentPassword?.isSet

    /** 密码输错太多次，用密码连接暂停多少秒（docs/03 §7 全局锁定）；没有暂停为 0。 */
    val passwordPausedSeconds: StateFlow<Int> = endpoint?.passwordPausedSeconds ?: MutableStateFlow(0)

    /** 当前临时密码（首页显示）。 */
    val temporaryPassword: StateFlow<String?> = password?.password ?: MutableStateFlow(null)

    /** 等待本机用户确认的连接请求（被控端确认窗口）。 */
    val pendingApproval: StateFlow<PendingApproval?> = approvals.pending

    /** 隐私屏与断开后锁屏（ADR-034）；本机不能提供时为 null，设置里不显示。 */
    private val privacy: PrivacyGuard? =
        rtc?.takeIf { privacyAvailable || lockAvailable }?.let { engine ->
            val host = environment.privacyHost
            PrivacyGuard(
                engine.privacyScreen,
                host,
                engine.sessionLock,
                engine::displays,
                { getString(Res.string.privacy_default_text) },
                scope,
            )
        }

    val privacyAvailable: Boolean get() = rtc?.privacyScreen != null && environment.privacyHost != null

    /** 断开后锁屏；Linux 只有它，没有隐私屏。 */
    val lockAvailable: Boolean get() = canBeControlled && rtc?.sessionLock != null

    /** 自动解锁（ADR-035）；本机不支持时为 null，设置里不显示。 */
    val autoUnlock: AutoUnlock? =
        rtc?.sessionUnlock?.let { system -> AutoUnlock(system, secrets, { key -> trust.controller(key) != null }, scope) }

    /** 检查与安装更新（ADR-037）；没有配置发布地址的构建为 null。 */
    val updates: UpdateManager? = createUpdateManager()

    private fun createUpdateManager(): UpdateManager? {
        val current = AppVersion.parse(BuildInfo.VERSION_NAME) ?: return null
        environment.webUpdate?.let { web ->
            return UpdateManager(DeployedVersion(web.deployedVersion), null, null, current, web.reload, scope)
        }
        if (BuildInfo.RELEASES_URL.isEmpty()) return null
        val http = platformHttpClient()
        val downloader = crypto?.let { primitives -> HttpPackageDownloader(http, { primitives.sha256(it) }, Dispatchers.Default) }
        return UpdateManager(GitHubReleases(http, BuildInfo.RELEASES_URL), environment.updateInstaller, downloader, current, null, scope)
    }

    /** 正在被控的会话（被控提示条）。 */
    val controlledSession: StateFlow<SecureSession?> = endpoint?.activeSession ?: MutableStateFlow(null)

    private val mutableControlledLink = MutableStateFlow<PeerLink?>(null)

    /** 被控会话的媒体连接（提示条据此提示屏幕录制授权）。 */
    val controlledLink: StateFlow<PeerLink?> = mutableControlledLink.asStateFlow()

    /** 本机能否发起加密连接。 */
    val canConnect: Boolean get() = controller != null && rtc != null

    /** 不能连接是因为浏览器的 WebRTC 被禁用：与“平台不支持”分开提示，用户关掉相应的扩展就能用。 */
    val webRtcDisabled: Boolean get() = environment.platform == DevicePlatform.WEB && rtc == null

    /** 本机身份指纹（docs/03 §10）：发现列表据此排除自己。 */
    private val ownFingerprint = MutableStateFlow<String?>(null)

    /** 局域网里发现的其他设备（首页与设备页的“局域网设备”）。 */
    val lanDevices: StateFlow<List<LanDevice>> =
        combine(lanNetwork?.devices ?: flowOf(emptyList()), ownFingerprint) { devices, own -> devices.filter { it.fingerprint != own } }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 被控端局域网直连的监听端口（未监听为 null）与首选地址。 */
    private val lanListening = MutableStateFlow<LanAddress?>(null)
    private val lanMutex = Mutex()
    private var lanPort: Int? = null

    /** 不能被控的设备是否正在发布“本机在”（ADR-030）。 */
    private var lanPresence = false

    /** 另一个进程正在以本机的身份共享屏幕（[yieldToSharing]）。 */
    private var sharingElsewhere = false

    private val mutableTrustOffer = MutableStateFlow<TrustedController?>(null)

    /** 刚结束的被控会话没有经过确认窗口、也没有信任对方：首页问一次要不要信任（ADR-029）。 */
    val trustOffer: StateFlow<TrustedController?> = mutableTrustOffer.asStateFlow()

    /** 正在被控的、还没有信任的设备，会话结束后用来询问。 */
    private var visitor: TrustedController? = null

    /** 它是本机用户在确认窗口里点了接受的：当时就能勾选信任，不再追问。 */
    private var visitorConfirmed = false

    private val keepAwake = MutableStateFlow(false)
    private val mutableKeepAwakeFailed = MutableStateFlow(false)

    /** 打开了“不让电脑自己睡眠”，但系统不答应。 */
    val keepAwakeFailed: StateFlow<Boolean> = mutableKeepAwakeFailed.asStateFlow()

    // 协程在这里启动后立即在别的线程上运行：它们用到的属性必须都声明在前面，否则可能读到还没初始化的 null。
    init {
        scope.launch { trust.load() }
        password?.refresh()
        if (lanNetwork != null && identity != null && crypto != null) {
            scope.launch {
                // 设备身份读不出来（如 iOS 没有钥匙串权限）时仍然浏览，只是排除不了本机；不能让异常带崩应用。
                try {
                    ownFingerprint.value = lanFingerprint(crypto.sha256(identity.publicKey()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(LOG_TAG, e) { "读取本机身份失败，局域网列表可能包含本机" }
                }
                // 主控端：一直浏览局域网（只收不发）；被控端的发布与监听随设置开关（applyLanSettings）。
                lanNetwork.startBrowsing()
            }
            // 连上服务器拿到设备码后重新发布：主控端输入设备码时，局域网里同一设备码的设备优先直连。
            signal?.let { client ->
                scope.launch {
                    client.deviceId.collect { lanMutex.withLock { if (lanPort != null) advertiseLocked() } }
                }
            }
            // 换 Wi-Fi、插拔网线后首页显示的局域网地址跟着变。
            scope.launch {
                while (isActive) {
                    delay(LAN_ADDRESS_REFRESH_MILLIS)
                    lanMutex.withLock { refreshLanAddress() }
                }
            }
        }
        signal?.let { client ->
            // 选了几个 STUN 时先量好哪个最快：连接时才量会白等几秒。换了网络会重新连上服务器，跟着再量一遍。
            if (environment.platform != DevicePlatform.WEB) {
                scope.launch {
                    client.state
                        .map { (it as? SignalState.Online)?.iceServers?.stunUrls().orEmpty() }
                        .distinctUntilChanged()
                        .collectLatest { urls ->
                            while (urls.size > 1) {
                                stunSelector.refresh(urls)
                                delay(STUN_REFRESH_MILLIS)
                            }
                        }
                }
            }
        }
        environment.keepAwake?.let { host -> scope.launch { holdAwake(host) } }
        endpoint?.let { controlled ->
            scope.launch {
                controlled.start()
                // 每次被控会话结束后更换临时密码（docs/03 §7）。
                controlled.sessionEnded.collect { password?.refresh() }
            }
            // 有人在猜密码：临时密码马上换掉（docs/03 §7）。
            scope.launch { controlled.passwordPausedSeconds.collect { if (it > 0) password?.refresh() } }
            // 被控会话建立后立即建媒体连接：offer 在会话里排队，被控端开始采集推流。
            scope.launch {
                // 对方看得到屏幕：只传文件的会话不盖隐私屏、不解锁，结束后也不锁屏（ADR-042）。
                var watched = false
                controlled.activeSession.collect { session ->
                    val filesOnly = session?.granted?.filesOnly == true
                    // 先让宿主显示浮条、再建媒体连接：对方能看到画面之前，本机一定已经有提示。
                    environment.controlledIndicator?.onSoundAllowed(session?.granted?.contains(SessionPermission.AUDIO) == true)
                    environment.controlledIndicator?.onSessionChanged(session?.peer?.name, filesOnly)
                    if (session != null && !filesOnly) {
                        watched = true
                        // 锁着时先点亮、盖好隐私屏，再解锁，旁边的人看不到桌面。
                        val locked = autoUnlock?.prepare(encodePublicKey(session.peer.publicKey)) == true
                        privacy?.onSessionStarted()
                        if (locked) autoUnlock?.unlock()
                    }
                    mutableControlledLink.value = session?.let(::openLink)
                    if (session == null && watched) {
                        watched = false
                        rtc?.stopScreenCapture()
                        privacy?.onSessionEnded()
                    }
                    offerTrust(session)
                }
            }
            environment.controlledIndicator?.let { indicator ->
                scope.launch { indicator.disconnectRequests.collect { controlled.activeSession.value?.close() } }
                // 对方正在取走、放入什么文件，浮条上要看得见（ADR-041）。
                scope.launch {
                    controlledLink
                        .flatMapLatest { it?.files?.transfers ?: flowOf(emptyList()) }
                        .map { it.current() }
                        .distinctUntilChanged()
                        .collect(indicator::onFileTransfer)
                }
                scope.launch {
                    controlledLink
                        .flatMapLatest { it?.sharingAudio ?: flowOf(null) }
                        .map { it == AudioStateKind.PLAYING }
                        .distinctUntilChanged()
                        .collect(indicator::onSoundSharing)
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
        val iceServers = iceServers()
        val relayed = relayOnly.value
        if (relayed && !hasRelay) {
            Log.w(LOG_TAG) { "打开了强制中继，但服务器没有提供中继" }
            scope.launch { secure.close("no-relay") }
            return null
        }
        return try {
            PeerLink(
                secure,
                engine,
                iceServers,
                environment.rtcBindAddress,
                scope,
                local = LocalCapabilities(environment.platform, environment.displayRefreshRate, remoteCursorDrawing),
                inputInjector = environment.controlledHost?.inputInjector ?: engine.inputInjector,
                clipboard = environment.clipboard,
                fileStore = environment.files?.store,
                privacy = privacy.takeIf { secure.role == SessionRole.CONTROLLED && !secure.granted.filesOnly },
                relayOnly = relayed,
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, e) { "无法创建媒体连接" }
            scope.launch { secure.close("connection-failed") }
            null
        }
    }

    private fun iceServers(): List<IceServerConfig> {
        val given = (signal?.state?.value as? SignalState.Online)?.iceServers.orEmpty()
        // 浏览器会同时问每一个 STUN，不用替它挑。
        val servers = if (environment.platform == DevicePlatform.WEB) given else stunSelector.prefer(given)
        return servers.withOwnRelay(ownRelay.value)
    }

    /** 有中继可用：服务器给的，或用户自己填的；“强制中继”没有它就连不上。 */
    val hasRelay: Boolean get() = iceServers().any { server -> server.urls.any { it.isRelayUrl } }

    /** 设置页里公共服务器的状态与检测（ADR-040）；本机用不了时为 null，不显示。 */
    val publicServers: PublicServerControls? =
        if (signal != null && publicSignal != null) {
            PublicServerControls(
                links = signal.publicLinks,
                probeMeeting = { withContext(Dispatchers.Default) { publicSignal.probe(it) } },
                probeStun = { server -> withContext(Dispatchers.Default) { rtc?.let { measureStun(it, server.url) } } },
            )
        } else {
            null
        }

    /**
     * 设置或更改固定密码；没有存下来返回 false。正在被控制时不处理：对方的键鼠也能点到，等于用一次性的临时密码给自己换来
     * 长期的权限（与 [trustController] 相同）。
     */
    suspend fun setPermanentPassword(password: String): Boolean =
        controlledSession.value == null && permanentPassword?.set(password) == true

    suspend fun removePermanentPassword(): Boolean = controlledSession.value == null && permanentPassword?.remove() == true

    /** “刷新”临时密码：旧密码立即作废。 */
    fun refreshTemporaryPassword() {
        password?.refresh()
    }

    /**
     * 主控端握手（docs/01 §7.2）：[publicKey] 为 lookup 返回的对方身份公钥（base64url）。免密连接时它必须就是保存的那个，
     * 不同说明对方重置过身份（或服务器给了假的），按“没有信任”处理、由调用方改问密码。
     * 取消调用即放弃连接（会通知对方）。
     */
    suspend fun connect(
        target: DeviceId,
        publicKey: String,
        credential: Credential,
        purpose: ConnectPurpose,
        peerPlatform: DevicePlatform?,
        onStage: (HandshakeStage) -> Unit,
    ): HandshakeOutcome {
        val handshake = controller ?: return HandshakeOutcome.Failed(CloseReason.PROTOCOL_ERROR)
        val key = decodePublicKey(publicKey) ?: return HandshakeOutcome.Failed(CloseReason.PROTOCOL_ERROR)
        if (!credential.accepts(key)) return HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.NOT_TRUSTED)
        val requested = requestedPermissions(purpose, peerPlatform)
        return withContext(Dispatchers.Default) {
            val first = handshake.connect(PeerAddress.Relay(target), key, credential.password, requested, onStage)
            followHandOver(first) {
                // 接手的进程用同一个身份登录后，同一设备码才会指向它。
                val online = lookup(target) as? LookupResult.Online
                if (online?.publicKey != publicKey) return@followHandOver null
                handshake.connect(PeerAddress.Relay(target), key, password = null, requested) { }
            }.also { rememberHost(it, deviceId = target, lanAddress = null) }
        }
    }

    private fun Credential.accepts(publicKey: ByteArray): Boolean =
        when (this) {
            is Credential.Password -> true
            is Credential.Trusted -> host.publicKey == encodePublicKey(publicKey)
            is Credential.Approved -> this.publicKey == encodePublicKey(publicKey)
        }

    private val Credential.password: String? get() = (this as? Credential.Password)?.value

    /**
     * 按被控端这次的答复更新记录（docs/03 §6.4）：对方信任本机时记为已确认；没有信任也记下它的公钥，以后先试免密，
     * 对方在会话结束后才点了信任也能直接连上（ADR-029）。答复是加密会话里收到的，不会被网络上的人伪造。
     */
    private suspend fun rememberHost(
        outcome: HandshakeOutcome,
        deviceId: DeviceId?,
        lanAddress: LanAddress?,
    ) {
        if (outcome !is HandshakeOutcome.Established) return
        val primitives = crypto ?: return
        val peer = outcome.session.peer
        trust.rememberHost(
            TrustedHost(
                publicKey = encodePublicKey(peer.publicKey),
                fingerprint = lanFingerprint(primitives.sha256(peer.publicKey)),
                name = peer.name.take(MAX_TRUSTED_NAME_LENGTH),
                platform = peer.platform,
                // 局域网里对方自报的设备码未经认证：没有确认过信任的设备不记，免得冒用别人的设备码、顶掉那台设备的记录。
                deviceId = deviceId.takeIf { outcome.trusted || lanAddress == null },
                lanAddress = lanAddress?.toString(),
                lastConnectedAtMillis = nowMillis(),
                confirmed = outcome.trusted,
            ),
        )
    }

    /** 主控端：从“信任的设备”里移除。只是本机不再列出它，对方那边的信任要在对方的设置里取消。 */
    fun forgetHost(host: TrustedHost) {
        scope.launch { trust.removeHost(host.publicKey) }
    }

    /** 被控端：取消信任，对方再连接时必须输入临时密码。进行中的会话不受影响。 */
    fun revokeController(publicKey: String) {
        scope.launch { trust.removeController(publicKey) }
    }

    /** 被控会话开始（[session]）与结束（null）时调用。 */
    private suspend fun offerTrust(session: SecureSession?) {
        if (session == null) {
            // 有确认窗口时用户当时就能勾选，没有勾就是不想信任，不再追问；设置里仍可以补上。
            mutableTrustOffer.value = visitor.takeIf { !visitorConfirmed }
            visitor = null
            return
        }
        mutableTrustOffer.value = null
        val publicKey = encodePublicKey(session.peer.publicKey)
        if (trust.controller(publicKey) != null) {
            visitor = null
            return
        }
        val controller =
            TrustedController(
                publicKey = publicKey,
                name = session.peer.name.take(MAX_TRUSTED_NAME_LENGTH),
                platform = session.peer.platform,
                reviewed = session.requested,
                granted = session.granted,
                lastConnectedAtMillis = nowMillis(),
            )
        visitor = controller
        visitorConfirmed = session.confirmed
        trust.noteRecentController(controller)
    }

    /** 正在控制本机的 [session] 是不是信任的设备。 */
    fun trusts(session: SecureSession): Boolean {
        val key = encodePublicKey(session.peer.publicKey)
        return trustedDevices.value.controllers.any { it.publicKey == key }
    }

    /**
     * 事后信任一台最近控制过本机的设备（ADR-029）。被控期间不处理：对方的键鼠也能点到这个按钮，自己给自己长期的免密权限。
     */
    fun trustController(controller: TrustedController) {
        if (controlledSession.value != null) return
        scope.launch {
            val recent = trust.load().recentControllers.firstOrNull { it.publicKey == controller.publicKey } ?: return@launch
            if (trust.rememberController(recent) && mutableTrustOffer.value?.publicKey == controller.publicKey) {
                mutableTrustOffer.value = null
            }
        }
    }

    fun dismissTrustOffer() {
        mutableTrustOffer.value = null
    }

    /** 被控时的确认（docs/03 §8）、隐私屏与断开后锁屏（ADR-034）；可以重复调用。 */
    fun applySecuritySettings(settings: AppSettings) {
        requireApproval.value = settings.requireApproval
        relayOnly.value = settings.relayOnly
        ownRelay.value = settings.ownRelay(environment.platform)
        privacy?.applySettings(settings)
        keepAwake.value = settings.keepAwake
    }

    /** 引擎不跟踪插拔电源，每隔一阵再告诉它一次。 */
    private suspend fun holdAwake(host: KeepAwake) {
        keepAwake.collectLatest { wanted ->
            do {
                val done = withContext(Dispatchers.Default) { host.set(wanted) }
                mutableKeepAwakeFailed.value = wanted && !done
                delay(KEEP_AWAKE_REFRESH_MILLIS)
            } while (wanted)
        }
    }

    /** 首页显示的本机设备码与服务器连接状态。 */
    val localDeviceStatus: StateFlow<LocalDeviceStatus> =
        combine(
            signalMode,
            signal?.state ?: flowOf(SignalState.Idle),
            signal?.deviceId ?: flowOf(null),
            lanListening,
        ) { mode, state, id, lanAddress ->
            toLocalStatus(mode, state, id).copy(lanAddress = lanAddress)
        }.stateIn(scope, SharingStarted.Eagerly, LocalDeviceStatus(deviceId = null, connection = ServerConnection.OFFLINE))

    /**
     * 按设置决定跨网络时怎么找到对方：自己的信令服务器优先（设置里的 signalServer，空则用打包者内置的
     * [BuildInfo.DEFAULT_SIGNAL_SERVER]），没有就用勾选的公共服务器（ADR-040）；都没有或开启“仅局域网”时断开。
     * 设置没变时什么也不做。
     */
    fun applySignalSettings(settings: AppSettings) {
        val address = settings.signalServer.trim().ifEmpty { BuildInfo.DEFAULT_SIGNAL_SERVER.trim() }
        val mode =
            when {
                settings.lanOnly -> SignalMode.LanOnly
                address.isEmpty() && !settings.usesPublicServers -> SignalMode.NotConfigured
                signal == null || (address.isEmpty() && publicSignal == null) -> SignalMode.NoIdentity
                address.isNotEmpty() -> SignalMode.Enabled(address)
                else -> SignalMode.Public(PublicServers.meeting(settings.publicMeeting), PublicServers.stun(settings.publicStun))
            }
        if (mode == signalMode.value) return
        signalMode.value = mode
        Log.i(LOG_TAG) { "信令模式：${mode::class.simpleName}" }
        connectSignal()
    }

    private fun connectSignal() {
        val mode = signalMode.value
        when {
            sharingElsewhere -> {
                signal?.stop()
            }

            mode is SignalMode.Enabled -> {
                signal?.useServer(mode.address)
            }

            mode is SignalMode.Public -> {
                signal?.usePublic(
                    PublicSignalConfig(mode.meeting, mode.stun, acceptsConnections = endpoint != null),
                )
            }

            else -> {
                signal?.stop()
            }
        }
    }

    /**
     * iOS 的广播扩展开始（[active]）或结束共享时调用（ADR-031）。扩展用的是同一个设备身份：同时连服务器会互相顶掉，
     * 局域网里也会出现两条记录，所以共享期间主应用让开。结束后重新读取信任的设备，扩展里可能新增过。
     */
    fun yieldToSharing(
        active: Boolean,
        settings: AppSettings,
    ) {
        if (sharingElsewhere == active) return
        sharingElsewhere = active
        connectSignal()
        applyLanSettings(settings)
        if (!active) scope.launch { trust.reload() }
    }

    /** 广播扩展里：主应用让用户接受了这个主控端，它马上会重连过来。 */
    fun expectController(
        publicKey: String,
        permissions: Set<SessionPermission>,
    ) = expected.expect(publicKey, TrustGrant(permissions, permissions))

    /** 广播扩展刚启动时：先只监听局域网，暂不连服务器。 */
    suspend fun prepareExtension() {
        val settings = settings.load()
        applySecuritySettings(settings)
        applyLanSettings(settings)
    }

    /** 广播扩展里：主应用改了设置或信任的设备，重新读取并生效。 */
    suspend fun reloadStored() {
        val settings = settings.load()
        trust.reload()
        applySecuritySettings(settings)
        applySignalSettings(settings)
        applyLanSettings(settings)
    }

    /**
     * 被控端的局域网发现与直连（docs/03 §10）：设置允许且本机可以被控时监听 `/v1/lan` 并经 mDNS 发布本机，否则停止。
     * 设置没变时什么也不做。
     */
    fun applyLanSettings(settings: AppSettings) {
        val network = lanNetwork ?: return
        val transport = lan ?: return
        if (!network.canListen || endpoint == null) {
            applyLanPresence(network, settings.acceptsLan && !sharingElsewhere)
            return
        }
        val enabled = settings.acceptsLan && !sharingElsewhere
        scope.launch {
            lanMutex.withLock {
                val running = lanPort != null
                if (enabled == running) return@withLock
                if (enabled) {
                    val port = network.startServer(LanAddress.DEFAULT_PORT) { transport.accept(it) }
                    if (port == null) {
                        Log.w(LOG_TAG) { "局域网直连无法监听端口，只能经服务器连接本机" }
                        return@withLock
                    }
                    lanPort = port
                    advertiseLocked()
                    refreshLanAddress()
                } else {
                    lanPort = null
                    network.stopAdvertising()
                    network.stopServer()
                    lanListening.value = null
                }
            }
        }
    }

    /**
     * 本机不能被控时只发布“本机在”：别人的列表里看得到它，并注明不能被控（ADR-030）。没有监听任何端口，
     * 端口号只是 mDNS 记录必须有的一项。
     */
    private fun applyLanPresence(
        network: LanNetwork,
        enabled: Boolean,
    ) {
        scope.launch {
            lanMutex.withLock {
                if (enabled == lanPresence) return@withLock
                lanPresence = enabled
                if (!enabled) {
                    network.stopAdvertising()
                    return@withLock
                }
                val fingerprint = ownFingerprint.value ?: ownFingerprint.first { it != null } ?: return@withLock
                network.advertise(
                    LanAdvertisement(
                        port = LanAddress.DEFAULT_PORT,
                        name = deviceName,
                        platform = environment.platform,
                        fingerprint = fingerprint,
                        deviceId = null,
                        controllable = false,
                    ),
                )
            }
        }
    }

    /** 发布内容（设备码在连上服务器后才有）变化时重新发布。调用方持有 [lanMutex]。 */
    private suspend fun advertiseLocked() {
        val network = lanNetwork ?: return
        val port = lanPort ?: return
        val fingerprint = ownFingerprint.value ?: ownFingerprint.first { it != null } ?: return
        network.advertise(
            LanAdvertisement(
                port = port,
                name = deviceName,
                platform = environment.platform,
                fingerprint = fingerprint,
                deviceId = signal?.deviceId?.value,
                acceptsInput = environment.platform.capabilities.canAcceptInput,
            ),
        )
    }

    private fun refreshLanAddress() {
        val port = lanPort ?: return
        lanListening.value = lanNetwork?.primaryAddress()?.let { LanAddress(it, port) }
    }

    /** 被控端的 `lan-hello`（docs/03 §10）；本机不接受被控或已关闭局域网直连时为 null，入站连接直接断开。 */
    private suspend fun lanHello(): LanMessage.Hello? {
        if (endpoint == null || lanPort == null) return null
        val device = localDevice ?: return null
        return LanMessage.Hello(
            protocol = ProtocolVersion.CURRENT,
            publicKey = encodePublicKey(device.identity.publicKey()),
            name = device.name,
            platform = device.platform,
            deviceId = signal?.deviceId?.value,
        )
    }

    /**
     * 主控端局域网直连（docs/03 §10）：连到 [target]、读出 `lan-hello`，在同一条连接上握手。
     * [expectedFingerprint] 来自发现列表：对方身份指纹与之不一致说明这个地址上已不是所选设备，按连不上处理。
     * 免密连接时要求对方的完整公钥就是保存的那个，指纹只有 64 位，不足以认定身份。
     * 会话结束或握手失败时关闭连接。
     */
    suspend fun connectLan(
        target: LanAddress,
        expectedFingerprint: String?,
        credential: Credential,
        purpose: ConnectPurpose,
        onStage: (HandshakeStage) -> Unit,
    ): LanConnectResult {
        return withContext(Dispatchers.Default) {
            val first = openLan(target, expectedFingerprint, credential, purpose, onStage)
            if (first !is LanOpened) return@withContext first.result
            val outcome =
                followHandOver(first.outcome) { port ->
                    val moved = LanAddress(target.host, port)
                    (openLan(moved, expectedFingerprint, Credential.Approved(first.publicKey), purpose) { } as? LanOpened)?.outcome
                }
            rememberHost(outcome, first.deviceId, target)
            LanConnectResult.Done(outcome)
        }
    }

    /** 连一次局域网地址的结果：[LanOpened] 为已经握手（不论成败）并知道对方是谁。 */
    private open class LanAttempt(
        val result: LanConnectResult,
    )

    private class LanOpened(
        val outcome: HandshakeOutcome,
        val publicKey: String,
        val deviceId: DeviceId?,
    ) : LanAttempt(LanConnectResult.Done(outcome))

    private suspend fun openLan(
        target: LanAddress,
        expectedFingerprint: String?,
        credential: Credential,
        purpose: ConnectPurpose,
        onStage: (HandshakeStage) -> Unit,
    ): LanAttempt {
        val transport = lan ?: return LanAttempt(LanConnectResult.Unreachable)
        val failed = LanAttempt(LanConnectResult.Done(HandshakeOutcome.Failed(CloseReason.PROTOCOL_ERROR)))
        val handshake = controller ?: return failed
        val primitives = crypto ?: return failed
        return when (val opened = transport.open(target)) {
            LanOpenResult.Unreachable -> {
                LanAttempt(LanConnectResult.Unreachable)
            }

            LanOpenResult.Incompatible -> {
                LanAttempt(LanConnectResult.Done(HandshakeOutcome.Failed(CloseReason.REJECTED, RejectReason.PROTOCOL_UNSUPPORTED)))
            }

            is LanOpenResult.Opened -> {
                val result = connectOpened(transport, handshake, primitives, opened, expectedFingerprint, credential, purpose, onStage)
                if (result is LanConnectResult.Done) {
                    LanOpened(result.outcome, opened.hello.publicKey, opened.hello.deviceId)
                } else {
                    LanAttempt(result)
                }
            }
        }
    }

    private suspend fun connectOpened(
        transport: LanPeerTransport,
        handshake: ControllerHandshake,
        primitives: CryptoProvider,
        opened: LanOpenResult.Opened,
        expectedFingerprint: String?,
        credential: Credential,
        purpose: ConnectPurpose,
        onStage: (HandshakeStage) -> Unit,
    ): LanConnectResult {
        var keepOpen = false
        try {
            val key = decodePublicKey(opened.hello.publicKey) ?: return LanConnectResult.Unreachable
            val replaced = expectedFingerprint != null && lanFingerprint(primitives.sha256(key)) != expectedFingerprint
            if (replaced || !credential.accepts(key)) {
                Log.w(LOG_TAG) { "${opened.address} 上已不是所选的设备（身份指纹不一致）" }
                return LanConnectResult.Unreachable
            }
            val requested = requestedPermissions(purpose, opened.hello.platform)
            val outcome = handshake.connect(opened.address, key, credential.password, requested, onStage)
            if (outcome is HandshakeOutcome.Established) {
                keepOpen = true
                scope.launch {
                    outcome.session.ended.first { it != null }
                    transport.close(opened.address)
                }
            }
            return LanConnectResult.Done(outcome)
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (!keepOpen) withContext(NonCancellable) { transport.close(opened.address) }
        }
    }

    /** 发起连接前查询对方是否在线（docs/01 §7.2 Resolving）。 */
    suspend fun lookup(target: DeviceId): LookupResult = signal?.lookup(target) ?: LookupResult.NotConnected

    fun close() {
        environment.controlledIndicator?.onSessionChanged(null)
        hub?.close()
        lanNetwork?.close()
        password?.close()
        signal?.stop()
        publicSignal?.close()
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

            is SignalMode.Enabled, is SignalMode.Public -> {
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
                val public = (mode as? SignalMode.Public)?.meeting.orEmpty()
                LocalDeviceStatus(deviceId, connection, publicServers = public.map { it.id }.toSet())
            }
        }

    private companion object {
        const val LOG_TAG = "app"
        const val LAN_ADDRESS_REFRESH_MILLIS = 15_000L

        /** 插拔电源后最多这么久跟上。 */
        const val KEEP_AWAKE_REFRESH_MILLIS = 30_000L
        const val STUN_REFRESH_MILLIS = 600_000L
    }
}
