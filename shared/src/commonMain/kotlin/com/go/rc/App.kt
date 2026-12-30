package com.go.rc

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.go.rc.controlled.SharingApproval
import com.go.rc.controlled.SharingCommand
import com.go.rc.controlled.SharingProcess
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.core.signal.LookupResult
import com.go.rc.data.ConnectionShareText
import com.go.rc.data.RecentConnection
import com.go.rc.data.TrustedHost
import com.go.rc.ui.components.label
import com.go.rc.ui.connect.PasswordDialog
import com.go.rc.ui.controlled.ApprovalDialog
import com.go.rc.ui.controlled.ControlledBanner
import com.go.rc.ui.devices.DeviceEntry
import com.go.rc.ui.devices.DevicesScreen
import com.go.rc.ui.devices.mergeDevices
import com.go.rc.ui.home.HomeActions
import com.go.rc.ui.home.HomeScreen
import com.go.rc.ui.home.RemoteDraft
import com.go.rc.ui.home.connectHint
import com.go.rc.ui.home.publicMismatch
import com.go.rc.ui.remote.RemoteScreen
import com.go.rc.ui.remote.touchRemote
import com.go.rc.ui.settings.AutoUnlockControls
import com.go.rc.ui.settings.SettingsScreen
import com.go.rc.ui.shell.AppShell
import com.go.rc.ui.shell.Destination
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.update.UpdateControls
import com.go.rc.ui.update.UpdateDialog
import com.go.rc.update.UpdateState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

/** 设置连续改动（如逐字输入服务器地址）时，停顿这么久才写盘一次。 */
private const val SETTINGS_SAVE_DEBOUNCE_MILLIS = 300L

/** 服务器地址或“仅局域网”改动后，停顿这么久才重连，逐字输入地址时不必每个字符都发起连接。 */
private const val SIGNAL_APPLY_DEBOUNCE_MILLIS = 800L

/** 握手完成后最多在首页等媒体连接这么久；连上了立即切到会话页，不会为了动画多等。 */
private const val HANDOFF_MILLIS = 1_500L

/** 启动后先让连接服务器、发现设备完成，再检查更新。 */
private const val UPDATE_FIRST_CHECK_MILLIS = 8_000L
private const val UPDATE_INTERVAL_MILLIS = 24 * 3_600_000L

private val NoUpdates: StateFlow<UpdateState> = MutableStateFlow(UpdateState.Idle)

/**
 * 六端共享的应用根界面；各平台宿主只负责创建窗口，并把平台与应用目录通过 [environment] 传进来。
 * [fontFamily] 只有 Web 传入（随应用打包的中文字体，见 WebApp）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun App(
    environment: AppEnvironment,
    fontFamily: FontFamily? = null,
) {
    val services = remember(environment) { AppServices(environment) }
    DisposableEffect(services) { onDispose { services.close() } }
    // iOS 的广播扩展接手后，它的设备码、密码与确认请求都显示在这里（ADR-032）。
    val sharingProcess = environment.sharingProcess
    val sharing = sharingProcess?.status?.collectAsState()?.value
    val handingOver = sharingProcess?.handingOver?.collectAsState()?.value == true
    val canBeControlled = services.canBeControlled
    val controlledHost = environment.controlledHost
    val inputEnabled = controlledHost?.inputEnabled?.collectAsState()?.value ?: true
    // 浏览器没有局域网发现，设备列表空着时不能说“正在查找”。
    val discoversLan = environment.platform != DevicePlatform.WEB
    // 只有这两个系统有随时可用的返回键或返回手势；iOS 没有，桌面上不能让 Esc 之类的键退出会话。
    val hasSystemBack = environment.platform == DevicePlatform.ANDROID || environment.platform == DevicePlatform.HARMONY_OS

    var settings by remember { mutableStateOf(AppSettings()) }
    val dark =
        when (settings.themeMode) {
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
    GoRcTheme(darkTheme = dark, fontFamily = fontFamily) {
        var destination by remember { mutableStateOf(Destination.HOME) }
        var settingsLoaded by remember { mutableStateOf(false) }
        var recentConnections by remember { mutableStateOf(emptyList<RecentConnection>()) }
        var session by remember { mutableStateOf<RemoteSession?>(null) }

        LaunchedEffect(services) {
            settings = services.settings.load()
            recentConnections = services.recentConnections.load()
            settingsLoaded = true
        }
        // 改动即保存：每次改动都会重启这个副作用，连续输入时只有停顿后的最后一次真正写盘。
        // 读取完成前不保存，避免用默认值覆盖已有设置。
        LaunchedEffect(services, settings, settingsLoaded) {
            if (!settingsLoaded) return@LaunchedEffect
            delay(SETTINGS_SAVE_DEBOUNCE_MILLIS)
            services.settings.save(settings)
            sharingProcess?.send(SharingCommand.Reload)
        }
        // 设置读完后立即连接信令服务器；之后的改动停顿一会儿再生效。
        var signalApplied by remember { mutableStateOf(false) }
        LaunchedEffect(services, settings.signalServer, settings.lanOnly, settings.publicMeeting, settings.publicStun, settingsLoaded) {
            if (!settingsLoaded) return@LaunchedEffect
            if (signalApplied) delay(SIGNAL_APPLY_DEBOUNCE_MILLIS)
            services.applySignalSettings(settings)
            signalApplied = true
        }
        val ownStatus by services.localDeviceStatus.collectAsState()
        val ownPassword by services.temporaryPassword.collectAsState()
        val ownApproval by services.pendingApproval.collectAsState()
        val localStatus = remember(sharing, ownStatus) { sharing?.toLocalStatus() ?: ownStatus }
        val temporaryPassword = if (sharing != null) sharing.password else ownPassword
        val pendingApproval = sharing?.approval?.let { rememberSharingApproval(it, sharingProcess) } ?: ownApproval
        val controlledSession by services.controlledSession.collectAsState()
        val controlledLink by services.controlledLink.collectAsState()
        // 没有连接时的状态：不能发起连接的网页一直显示原因，改动输入框也不清掉。
        val idleStatus = if (environment.secureContext) ConnectStatus.Idle else ConnectStatus.InsecurePage
        var connectStatus by remember { mutableStateOf(idleStatus) }
        var passwordPrompt by remember { mutableStateOf<PasswordPrompt?>(null) }
        var connectJob by remember { mutableStateOf<Job?>(null) }
        // 被控端的局域网发现与直连随设置开关（ADR-024）。
        LaunchedEffect(services, settings.acceptsLan, settingsLoaded) {
            if (settingsLoaded) services.applyLanSettings(settings)
        }
        val yielding = sharing != null && !handingOver
        LaunchedEffect(services, yielding, settingsLoaded) {
            if (settingsLoaded) services.yieldToSharing(yielding, settings)
        }
        // 被控时的确认、隐私屏与断开后锁屏；设置读完之前按“需要确认”处理。整份设置一变就生效：只盯着其中几项，
        // 以后加了新的就会漏掉，要重启应用才起作用。
        LaunchedEffect(services, settings, settingsLoaded) {
            if (settingsLoaded) services.applySecuritySettings(settings)
        }
        LaunchedEffect(environment.autostart, settingsLoaded) {
            if (!settingsLoaded || settings.autostartDecided) return@LaunchedEffect
            val decided = applyAutostartDefault(settings, environment.autostart).autostartDecided
            // 登记要等一会儿系统，期间用户可能改了别的设置：只更新这一项。
            settings = settings.copy(autostartDecided = settings.autostartDecided || decided)
        }
        // 检查更新（ADR-037）：启动后稍等一会儿查一次，之后每天一次。“仅局域网”承诺不连任何服务器，不自动检查。
        val updates = services.updates
        val updateState by (updates?.state ?: NoUpdates).collectAsState()
        var updatePrompt by remember { mutableStateOf(false) }
        val autoCheck = settingsLoaded && settings.autoCheckUpdate && !settings.lanOnly
        LaunchedEffect(updates, autoCheck) {
            if (updates == null || !autoCheck) return@LaunchedEffect
            delay(UPDATE_FIRST_CHECK_MILLIS)
            while (true) {
                updates.check(quiet = true)
                val found = (updates.state.value as? UpdateState.Available)?.update
                if (found != null && found.version.toString() != settings.skippedUpdate) updatePrompt = true
                delay(UPDATE_INTERVAL_MILLIS)
            }
        }
        val visibleDevices by services.lanDevices.collectAsState()
        // 只作主控端的设备只在列表里显示；找地址、认设备时都不考虑它们，否则会去连一个没有监听的端口。
        val lanDevices = remember(visibleDevices) { visibleDevices.filter { it.controllable } }
        val trustedDevices by services.trustedDevices.collectAsState()
        val trustOffer by services.trustOffer.collectAsState()
        var remoteDraft by remember { mutableStateOf(RemoteDraft()) }
        val scope = rememberCoroutineScope()
        val devices =
            remember(trustedDevices.hosts, visibleDevices, recentConnections) {
                mergeDevices(trustedDevices.hosts, visibleDevices, recentConnections)
            }
        // 握手在后台线程回调进度，切回界面协程再改状态。
        val onStage: (HandshakeStage) -> Unit = { stage ->
            scope.launch {
                if (connectStatus.inProgress) {
                    connectStatus =
                        when (stage) {
                            HandshakeStage.AUTHENTICATING -> ConnectStatus.Authenticating
                            HandshakeStage.AWAITING_APPROVAL -> ConnectStatus.AwaitingApproval
                        }
                }
            }
        }
        val finish: (ConnectRequest, HandshakeOutcome) -> ConnectStatus = { request, outcome ->
            when (outcome) {
                is HandshakeOutcome.Established -> {
                    session = RemoteSession(request, outcome.session, services.openLink(outcome.session))
                    ConnectStatus.Idle
                }

                is HandshakeOutcome.Failed -> {
                    ConnectStatus.Ended(outcome.reason, outcome.rejectReason, outcome.retryAfterSeconds)
                }
            }
        }
        // 免密连接的结果：对方已经取消了信任（或装的是不支持免密的旧版本）时改问密码，其余与口令连接相同。
        val finishTrusted: (ConnectRequest, Route, TrustedHost, HandshakeOutcome) -> ConnectStatus = { request, route, host, outcome ->
            val refused = (outcome as? HandshakeOutcome.Failed)?.rejectReason
            if (refused == RejectReason.NOT_TRUSTED || refused == RejectReason.NOT_ALLOWED) {
                // 对方从没说过信任本机时只是试一下，不提“取消了信任”。
                passwordPrompt = PasswordPrompt(request, route, trustRefused = host.confirmed)
                ConnectStatus.Idle
            } else {
                finish(request, outcome)
            }
        }
        // 经服务器（docs/01 §7.2）：查找对方 → 输入临时密码（粘贴过、或对方信任本机时不问）→ 握手 → 等待对方接受。
        val resolveRelay: suspend (ConnectRequest, DeviceId, TrustedHost?) -> ConnectStatus = { request, deviceId, trustedHost ->
            when (val result = services.lookup(deviceId)) {
                is LookupResult.Online -> {
                    val publicKey = result.publicKey
                    val password = request.password
                    when {
                        publicKey == null -> {
                            ConnectStatus.Failed
                        }

                        password != null -> {
                            connectStatus = ConnectStatus.Authenticating
                            finish(
                                request,
                                services.connect(
                                    deviceId,
                                    publicKey,
                                    Credential.Password(password),
                                    request.viewOnly,
                                    request.peerPlatform,
                                    onStage,
                                ),
                            )
                        }

                        trustedHost != null -> {
                            connectStatus = ConnectStatus.Authenticating
                            finishTrusted(
                                request,
                                Route.Relay(deviceId, publicKey),
                                trustedHost,
                                services.connect(
                                    deviceId,
                                    publicKey,
                                    Credential.Trusted(trustedHost),
                                    request.viewOnly,
                                    trustedHost.platform,
                                    onStage,
                                ),
                            )
                        }

                        else -> {
                            passwordPrompt = PasswordPrompt(request, Route.Relay(deviceId, publicKey))
                            ConnectStatus.Idle
                        }
                    }
                }

                LookupResult.Offline, LookupResult.TimedOut -> {
                    if (localStatus.publicServers.isEmpty()) ConnectStatus.PeerOffline else ConnectStatus.PeerNotFound
                }

                LookupResult.NotConnected -> {
                    ConnectStatus.NotConnected
                }

                is LookupResult.Failed -> {
                    ConnectStatus.Failed
                }
            }
        }
        // 局域网直连（docs/03 §10）：连不上且还知道设备码时改经服务器。
        val runLan: suspend (ConnectRequest, Route.Lan, String) -> ConnectStatus = { request, route, password ->
            val credential = Credential.Password(password)
            when (val result = services.connectLan(route.address, route.fingerprint, credential, request.viewOnly, onStage)) {
                is LanConnectResult.Done -> {
                    finish(request, result.outcome)
                }

                LanConnectResult.Unreachable -> {
                    val fallback = route.fallback
                    if (fallback == null) {
                        ConnectStatus.LanUnreachable
                    } else {
                        connectStatus = ConnectStatus.Resolving
                        resolveRelay(request.copy(password = password), fallback, null)
                    }
                }
            }
        }
        // 信任了本机的设备（docs/01 §7.3）：先直连，连不上再经服务器。没连服务器时不去查找，直接说明局域网里连不上。
        val connectTrusted: suspend (ConnectRequest, TrustedHost) -> ConnectStatus = { request, host ->
            val deviceId = host.deviceId?.takeIf { localStatus.connection == ServerConnection.ONLINE }
            val direct =
                host.lanAddresses(lanDevices).firstNotNullOfOrNull { address ->
                    val result = services.connectLan(address, host.fingerprint, Credential.Trusted(host), request.viewOnly, onStage)
                    (result as? LanConnectResult.Done)?.let { Route.Lan(address, host.fingerprint, fallback = deviceId) to it.outcome }
                }
            when {
                direct != null -> {
                    finishTrusted(request, direct.first, host, direct.second)
                }

                deviceId != null -> {
                    connectStatus = ConnectStatus.Resolving
                    resolveRelay(request, deviceId, host)
                }

                else -> {
                    ConnectStatus.LanUnreachable
                }
            }
        }
        val connect: (ConnectRequest) -> Unit = connect@{ request ->
            if (connectStatus.inProgress || session != null) return@connect
            if (!environment.secureContext) {
                connectStatus = ConnectStatus.InsecurePage
                return@connect
            }
            if (!services.canConnect) {
                connectStatus = if (services.webRtcDisabled) ConnectStatus.WebRtcDisabled else ConnectStatus.Unsupported
                return@connect
            }
            // 粘贴的连接信息带着密码时按密码连，否则对方信任本机就免密。
            val trustedHost = if (request.password == null) trustedHostFor(request.target, trustedDevices.hosts, lanDevices) else null
            // null：经服务器（先查找对方）；否则局域网直连。
            val route: Route.Lan? =
                when (val target = request.target) {
                    is ConnectTarget.Trusted -> {
                        null
                    }

                    is ConnectTarget.Lan -> {
                        Route.Lan(target.address, target.fingerprint, fallback = null)
                    }

                    is ConnectTarget.Device -> {
                        // 设备码对应的设备就在局域网里：直连，不经服务器；粘贴的连接信息带了地址时先试它。
                        val nearby = lanDevices.firstOrNull { it.deviceId == target.deviceId }
                        when {
                            nearby != null -> Route.Lan(nearby.address, nearby.fingerprint, fallback = target.deviceId)
                            target.lanHint != null -> Route.Lan(target.lanHint, null, fallback = target.deviceId)
                            else -> null
                        }
                    }
                }
            // 强制中继：不管对方在不在局域网里，都按设备码经服务器连。
            val relayTarget = if (settings.relayOnly) relayTarget(request.target, trustedHost, lanDevices) else null
            if (settings.relayOnly) {
                val problem =
                    when {
                        relayTarget == null -> ConnectStatus.RelayOnly
                        localStatus.connection != ServerConnection.ONLINE -> ConnectStatus.NotConnected
                        !services.hasRelay -> ConnectStatus.NoRelay
                        else -> null
                    }
                if (problem != null) {
                    connectStatus = problem
                    return@connect
                }
            }
            val password = request.password
            connectStatus = ConnectStatus.Resolving
            connectJob =
                scope.launch {
                    connectStatus =
                        when {
                            relayTarget != null -> {
                                resolveRelay(request, relayTarget, trustedHost)
                            }

                            trustedHost != null -> {
                                connectTrusted(request, trustedHost)
                            }

                            route == null -> {
                                resolveRelay(request, (request.target as ConnectTarget.Device).deviceId, null)
                            }

                            password != null -> {
                                runLan(request, route, password)
                            }

                            else -> {
                                passwordPrompt = PasswordPrompt(request, route)
                                ConnectStatus.Idle
                            }
                        }
                }
        }
        // 开发联调（AppEnvironment.debugConnect）：设置载入后按给定的连接信息自动连接一次。
        LaunchedEffect(environment.debugConnect, settingsLoaded) {
            val text = environment.debugConnect ?: return@LaunchedEffect
            if (!settingsLoaded) return@LaunchedEffect
            val share = ConnectionShareText.parse(text) ?: return@LaunchedEffect
            val target =
                share.lanAddress?.let { ConnectTarget.Lan(it) }
                    ?: share.deviceId?.let { ConnectTarget.Device(it) }
                    ?: return@LaunchedEffect
            connect(ConnectRequest(target, viewOnly = false, password = share.password))
        }
        val authenticate: (PasswordPrompt, String) -> Unit = { prompt, password ->
            passwordPrompt = null
            connectStatus = if (prompt.route is Route.Lan) ConnectStatus.Resolving else ConnectStatus.Authenticating
            connectJob =
                scope.launch {
                    connectStatus =
                        when (val route = prompt.route) {
                            is Route.Relay -> {
                                val credential = Credential.Password(password)
                                finish(
                                    prompt.request,
                                    services.connect(
                                        route.deviceId,
                                        route.publicKey,
                                        credential,
                                        prompt.request.viewOnly,
                                        prompt.request.peerPlatform,
                                        onStage,
                                    ),
                                )
                            }

                            is Route.Lan -> {
                                runLan(prompt.request, route, password)
                            }
                        }
                }
        }
        val activeSession = session
        val endSession: () -> Unit = {
            session = null
            activeSession?.let { scope.launch { it.secure.close() } }
        }
        val cancelConnect: () -> Unit = {
            connectJob?.cancel()
            connectJob = null
            connectStatus = ConnectStatus.Idle
            endSession()
        }
        // 在列表里选中一台设备：填进输入框（失败后可以直接再点“远程控制”），然后发起连接，进度在首页看。
        val openDevice: (DeviceEntry, Boolean) -> Unit = { entry, viewOnly ->
            if (entry.controllable && !connectStatus.inProgress && activeSession == null) {
                destination = Destination.HOME
                remoteDraft = RemoteDraft.forDevice(entry)
                remoteDraft.target()?.let { connect(ConnectRequest(it, viewOnly || entry.viewOnly, peerPlatform = entry.platform)) }
            }
        }
        // 握手完成后先留在首页，等媒体连接建好再切到会话页，连接过程在同一个画面里走完；迟迟连不上时也切过去，
        // 会话页会显示安全码与原因。
        var sessionVisible by remember(activeSession) { mutableStateOf(false) }
        LaunchedEffect(activeSession) {
            val link = activeSession?.link
            if (link != null) withTimeoutOrNull(HANDOFF_MILLIS) { link.state.first { it !is LinkState.Connecting } }
            sessionVisible = activeSession != null
        }
        // 桌面收起到后台（ADR-038）：看不到画面了，主控会话与正在进行的连接随之结束；有人等着确认时把窗口叫出来。
        val background = environment.background
        val windowShown = background?.windowShown?.collectAsState()?.value ?: true
        LaunchedEffect(background, settings.keepRunning, settingsLoaded) {
            if (settingsLoaded) background?.setKeepRunning(settings.keepRunning)
        }
        LaunchedEffect(windowShown) { if (!windowShown && (activeSession != null || connectStatus.inProgress)) cancelConnect() }
        LaunchedEffect(background, pendingApproval) { if (pendingApproval != null) background?.bringToFront() }
        // 系统的返回（Android、鸿蒙）：先回首页，再取消正在进行的连接；在首页空闲时交还系统，应用退到后台。会话页自己处理。
        val remoteShown = activeSession != null && sessionVisible
        val connecting = connectStatus.inProgress || activeSession != null
        BackHandler(enabled = hasSystemBack && !remoteShown && (destination != Destination.HOME || connecting)) {
            if (destination != Destination.HOME) destination = Destination.HOME else cancelConnect()
        }
        // 连上并知道走的是哪种链路后记进最近连接（docs/01 §8.3）。
        LaunchedEffect(activeSession) {
            val remote = activeSession ?: return@LaunchedEffect
            val path =
                remote.link
                    ?.state
                    ?.onEach { if (it is LinkState.Connected) remote.everConnected = true }
                    ?.mapNotNull { (it as? LinkState.Connected)?.path }
                    ?.first() ?: return@LaunchedEffect
            val deviceId = remote.knownDeviceId() ?: return@LaunchedEffect
            val peer = remote.secure.peer
            val name = peer.name.take(MAX_TRUSTED_NAME_LENGTH)
            recentConnections = services.recentConnections.record(RecentConnection(name, deviceId, path, nowMillis(), peer.platform))
        }
        // 触屏的会话页是全黑的，系统栏图标要用浅色。
        var filesPage by remember { mutableStateOf(false) }
        val blackout = remoteShown && touchRemote && !filesPage
        val followsSystem = settings.themeMode == ThemeMode.SYSTEM && !blackout
        LaunchedEffect(dark, blackout, followsSystem) { environment.onAppearanceChange?.invoke(dark || blackout, followsSystem) }
        // 会话中切换画质（docs/01 §6.3）：档位、帧率上限或编码偏好变化时发给被控端，进入会话时先发一次。
        LaunchedEffect(activeSession?.link, settings.qualityMode, settings.maxFps, settings.codecPreference) {
            activeSession?.link?.setQuality(settings.qualityMode, settings.maxFps, settings.codecPreference)
        }
        // 对方结束会话或检测到篡改时回到首页并提示原因；本方断开直接回首页。
        LaunchedEffect(activeSession) {
            val remote = activeSession ?: return@LaunchedEffect
            val reason = remote.secure.ended.first { it != null }
            session = null
            if (reason != CloseReason.LOCAL_HANGUP && reason != null) {
                // 公共服务器只管牵线：找到了对方却从来没有连上，多半是两边的 NAT 打不通，告诉用户可以怎么办。
                val blocked =
                    reason == CloseReason.NETWORK_FAILED && !remote.everConnected && !services.hasRelay &&
                        localStatus.publicServers.isNotEmpty() && remote.secure.peer.address is PeerAddress.Relay
                connectStatus = if (blocked) ConnectStatus.NoDirectPath else ConnectStatus.Ended(reason)
            }
        }

        // 本机正在被别人控制的提示。
        val controlledBanners: @Composable () -> Unit = {
            controlledSession?.let { controlled ->
                ControlledBanner(
                    peerName = controlled.peer.name,
                    link = controlledLink,
                    developmentLaunch = environment.developmentLaunch,
                    host = environment.screenShareHost,
                    inputHost = controlledHost,
                    filesHost = environment.files,
                    onDisconnect = { scope.launch { controlled.close() } },
                    startInset = environment.windowControlsWidth.dp,
                )
            }
            sharing?.peerName?.let { peer ->
                ControlledBanner(
                    peer,
                    link = null,
                    developmentLaunch = false,
                    onDisconnect = { sharingProcess.send(SharingCommand.Disconnect) },
                )
            }
        }
        Column(modifier = Modifier.fillMaxSize()) {
            // 会话页上不插在画面上方，否则提示出现、消失时画面会突然变小、变大。
            if (!remoteShown) controlledBanners()
            Box(modifier = Modifier.weight(1f)) {
                if (activeSession != null && sessionVisible) {
                    RemoteScreen(
                        peerName =
                            activeSession.secure.peer.name
                                .ifBlank { activeSession.request.target.label },
                        safetyNumber = activeSession.secure.safetyNumber,
                        remotePlatform = activeSession.secure.peer.platform,
                        viewOnly = SessionPermission.CONTROL_INPUT !in activeSession.secure.granted,
                        link = activeSession.link,
                        qualityMode = settings.qualityMode,
                        onQualityModeChange = { settings = settings.copy(qualityMode = it) },
                        onDisconnect = endSession,
                        hasSystemBack = hasSystemBack,
                        fullscreen = environment.fullscreen,
                        overlay = environment.pictureOverlay,
                        windowControlsWidth = environment.windowControlsWidth.dp,
                        filesHost = environment.files,
                        localName = environment.deviceName ?: stringResource(environment.platform.label),
                        localPlatform = environment.platform,
                        onFilesPageShown = { filesPage = it },
                    )
                    // 触屏上直接浮在画面上；桌面的画面盖得住它，靠窗口之外一直置顶的浮条提示（docs/01 §7.4）。
                    if (touchRemote) controlledBanners()
                } else {
                    AppShell(
                        destination = destination,
                        onDestinationChange = { destination = it },
                        connection = localStatus.connection,
                        publicServers = localStatus.publicServers.isNotEmpty(),
                        windowControlsWidth = if (controlledSession == null) environment.windowControlsWidth.dp else 0.dp,
                    ) { contentModifier ->
                        when (destination) {
                            Destination.HOME -> {
                                HomeScreen(
                                    canBeControlled = canBeControlled,
                                    localName = environment.deviceName ?: stringResource(environment.platform.label),
                                    acceptsInput = environment.platform.capabilities.canAcceptInput,
                                    localStatus = localStatus,
                                    temporaryPassword = temporaryPassword,
                                    clipboard = environment.clipboard,
                                    draft = remoteDraft,
                                    peerName = remoteDraft.peerName(devices),
                                    devices = devices,
                                    discoversLan = discoversLan,
                                    connectStatus = if (activeSession != null) ConnectStatus.Negotiating else connectStatus,
                                    actions =
                                        HomeActions(
                                            onDraftChange = { draft ->
                                                remoteDraft = draft
                                                if (!connectStatus.inProgress) connectStatus = idleStatus
                                            },
                                            onConnect = connect,
                                            onCancelConnect = cancelConnect,
                                            onRefreshPassword = {
                                                if (sharing != null) {
                                                    sharingProcess.send(SharingCommand.RefreshPassword)
                                                } else {
                                                    services.refreshTemporaryPassword()
                                                }
                                            },
                                            onOpenDevice = { openDevice(it, false) },
                                            onShowAllDevices = { destination = Destination.DEVICES },
                                        ),
                                    modifier = contentModifier,
                                    hint = connectHint(environment, localStatus.connection),
                                    onEnableInput = controlledHost?.takeIf { !inputEnabled }?.let { it::openInputSettings },
                                    trustOffer = trustOffer,
                                    onTrust = services::trustController,
                                    onDismissTrust = services::dismissTrustOffer,
                                    onStopSharing =
                                        sharing?.let { { sharingProcess.send(SharingCommand.Stop) } },
                                    mismatch =
                                        publicMismatch(remoteDraft, settings) { settings = settings.toggleMeeting(it) }
                                            .takeIf { services.publicServers != null },
                                )
                            }

                            Destination.DEVICES -> {
                                DevicesScreen(
                                    devices = devices,
                                    discoversLan = discoversLan,
                                    onConnect = openDevice,
                                    onRemove = { entry ->
                                        entry.trusted?.let(services::forgetHost)
                                        entry.recent?.let { recent ->
                                            scope.launch { recentConnections = services.recentConnections.remove(recent.deviceId) }
                                        }
                                    },
                                    modifier = contentModifier,
                                )
                            }

                            Destination.SETTINGS -> {
                                SettingsScreen(
                                    settings,
                                    services.engine,
                                    onRunSelfTest = services::runConnectionSelfTest,
                                    onChange = { settings = it },
                                    // 不能被控的平台没有需要确认的连接，不显示“安全”与“信任的设备”分组。
                                    trustedControllers = trustedDevices.controllers.takeIf { canBeControlled },
                                    recentControllers = trustedDevices.recentControllers,
                                    // 被控期间不能添加：对方也能点到这个按钮（ADR-029）。
                                    canTrust = controlledSession == null && sharing?.peerName == null,
                                    onRevokeController = {
                                        services.revokeController(it.publicKey)
                                        sharingProcess?.send(SharingCommand.Reload)
                                    },
                                    onTrustController = services::trustController,
                                    systemAsksForScreen = environment.screenShareHost != null,
                                    privacyHost = environment.privacyHost.takeIf { services.privacyAvailable },
                                    canLock = services.lockAvailable,
                                    autoUnlock =
                                        services.autoUnlock?.let { unlock ->
                                            val state by unlock.state.collectAsState()
                                            AutoUnlockControls(state, unlock::enable, unlock::disable)
                                        },
                                    autostart = environment.autostart,
                                    canKeepRunning = background != null,
                                    platform = environment.platform,
                                    publicServers = services.publicServers,
                                    updates =
                                        updates?.let { manager ->
                                            UpdateControls(updateState, onCheck = {
                                                scope.launch {
                                                    manager.check(quiet = false)
                                                    updatePrompt = manager.state.value is UpdateState.Available
                                                }
                                            }, onShow = { updatePrompt = true }, blocked = controlledSession != null)
                                        },
                                    modifier = contentModifier,
                                )
                            }
                        }
                    }
                }
            }
        }

        passwordPrompt?.let { prompt ->
            PasswordDialog(
                deviceIdText = prompt.request.target.label,
                trustRefused = prompt.trustRefused,
                onSubmit = { password -> authenticate(prompt, password) },
                onDismiss = { passwordPrompt = null },
            )
        }
        // 正在远程（无论哪一端）时不弹：主控端会挡住画面，被控端对方也点得到。
        if (updatePrompt && activeSession == null && controlledSession == null) {
            val uriHandler = LocalUriHandler.current
            UpdateDialog(
                updateState,
                environment.platform,
                onStart = { updates?.start() },
                onOpenPage = {
                    uriHandler.openUri(it)
                    updatePrompt = false
                },
                onCancelDownload = { updates?.cancel() },
                onSkip = {
                    settings = settings.copy(skippedUpdate = it.version.toString())
                    updatePrompt = false
                },
                onDismiss = { updatePrompt = false },
            )
        }
        pendingApproval?.let { pending -> ApprovalDialog(pending, environment.platform) }
    }
}

/** 把扩展里等待确认的连接变成确认窗口用的请求；答复送回扩展。 */
@Composable
private fun rememberSharingApproval(
    approval: SharingApproval,
    process: SharingProcess,
): PendingApproval {
    val answer = remember(approval.sessionId) { CompletableDeferred<Approval?>() }
    LaunchedEffect(answer) { process.send(SharingCommand.Answer.of(approval.sessionId, answer.await())) }
    return remember(answer) { PendingApproval(approval.toRequest(), answer) }
}

/** 强制中继时用哪个设备码去找对方：输入的、信任时记下的，或局域网里发现的；都没有就连不了。 */
internal fun relayTarget(
    target: ConnectTarget,
    trustedHost: TrustedHost?,
    lanDevices: List<LanDevice>,
): DeviceId? =
    when (target) {
        is ConnectTarget.Device -> target.deviceId
        is ConnectTarget.Trusted -> target.host.deviceId
        is ConnectTarget.Lan -> trustedHost?.deviceId ?: lanDevices.firstOrNull { it.address == target.address }?.deviceId
    }

/** 连接路线：经服务器（[Relay.publicKey] 为服务器登记的对方身份公钥，base64url），或局域网直连。 */
private sealed interface Route {
    class Relay(
        val deviceId: DeviceId,
        val publicKey: String,
    ) : Route

    /** [fingerprint] 来自发现列表，连上后核对；[fallback] 为局域网连不上时改经服务器连接的设备码。 */
    class Lan(
        val address: LanAddress,
        val fingerprint: String?,
        val fallback: DeviceId?,
    ) : Route
}

/** 等待输入密码的连接；[trustRefused] 为 true 表示先试过免密连接，对方没有信任本机（或已取消）。 */
private class PasswordPrompt(
    val request: ConnectRequest,
    val route: Route,
    val trustRefused: Boolean = false,
)

/** 主控端已建立的加密会话与其上的媒体连接（本机没有传输实现时 [link] 为 null）。 */
private class RemoteSession(
    val request: ConnectRequest,
    val secure: SecureSession,
    val link: PeerLink?,
) {
    /** 媒体连接建成过：之后再断是网络中断，从没建成过才可能是两边的网络打不通。 */
    var everConnected = false

    /**
     * 对方的设备码：服务器认证过的、用户自己输入的，或信任记录里的。局域网设备自报的设备码未经认证（docs/03 §10），
     * 记下来以后可能连到别的机器，所以不用。
     */
    fun knownDeviceId(): DeviceId? =
        secure.peer.deviceId ?: when (val target = request.target) {
            is ConnectTarget.Device -> target.deviceId
            is ConnectTarget.Trusted -> target.host.deviceId
            is ConnectTarget.Lan -> null
        }
}
