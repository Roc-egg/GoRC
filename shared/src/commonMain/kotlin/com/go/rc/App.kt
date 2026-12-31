package com.go.rc

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import com.go.rc.core.model.capabilities
import com.go.rc.core.model.filesOnly
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.Approval
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.signal.LanDevice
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
import com.go.rc.ui.remote.SoundSwitch
import com.go.rc.ui.remote.touchRemote
import com.go.rc.ui.session.ConnectContext
import com.go.rc.ui.session.Connector
import com.go.rc.ui.session.OpenSessions
import com.go.rc.ui.session.RemoteSession
import com.go.rc.ui.session.SessionFilesPage
import com.go.rc.ui.session.isPeerOf
import com.go.rc.ui.session.sessionWindows
import com.go.rc.ui.settings.AutoUnlockControls
import com.go.rc.ui.settings.SettingsScreen
import com.go.rc.ui.settings.UnattendedControls
import com.go.rc.ui.shell.AppShell
import com.go.rc.ui.shell.Destination
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.update.UpdateControls
import com.go.rc.ui.update.UpdateDialog
import com.go.rc.ui.update.UpdateInterrupts
import com.go.rc.update.UpdateState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.time.TimeSource

/** 设置连续改动（如逐字输入服务器地址）时，停顿这么久才写盘一次。 */
private const val SETTINGS_SAVE_DEBOUNCE_MILLIS = 300L

/** 服务器地址或“仅局域网”改动后，停顿这么久才重连，逐字输入地址时不必每个字符都发起连接。 */
private const val SIGNAL_APPLY_DEBOUNCE_MILLIS = 800L

/** 换一种方式连同一台设备时，先断开的那个会话要这么久才在对方那里收完尾。 */
private const val SAME_PEER_GAP_MILLIS = 600L

/** 后台标签的帧率上限。 */
private const val BACKGROUND_FPS = 1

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
        // 用户自己点了检查：正在远程时也要显示。
        var updateAsked by remember { mutableStateOf(false) }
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
        // 连接过程中设置与设备列表会变，每次都取最新的。
        val currentLan by rememberUpdatedState(lanDevices)
        val currentHosts by rememberUpdatedState(trustedDevices.hosts)
        val currentStatus by rememberUpdatedState(localStatus)
        val connecting =
            remember(services) {
                ConnectContext(
                    scope,
                    { services },
                    environment.files,
                    environment.secureContext,
                    settings = { settings },
                    lanDevices = { currentLan },
                    trustedHosts = { currentHosts },
                    localStatus = { currentStatus },
                )
            }
        // 桌面能同时开几个会话，各在自己的窗口里（ADR-042）；手机与网页只有一个，占满整个界面。
        val appWindows = environment.windows
        val sessions = remember(connecting) { OpenSessions(connecting) }
        var single by remember { mutableStateOf<RemoteSession?>(null) }
        val home =
            remember(connecting) {
                Connector(connecting) { established ->
                    if (appWindows != null) {
                        sessions.open(established)
                    } else {
                        single = established
                        if (established.request.purpose == ConnectPurpose.FILES) established.openFiles()
                    }
                }
            }
        val connect: (ConnectRequest) -> Unit = { request ->
            val open = sessions.find { it.isPeerOf(request.target, trustedDevices.hosts, lanDevices) }
            when {
                open == null -> {
                    home.connect(request)
                }

                // 正在控制的设备沿用那个会话传文件；已经开着的叫到前面。
                request.purpose == ConnectPurpose.FILES && open.session?.files != null -> {
                    open.session?.openFiles()
                }

                // 只是在看、现在要控制的，得重新连一次才有权限。
                request.purpose == open.request.purpose ||
                    (request.purpose == ConnectPurpose.VIEW && open.request.purpose == ConnectPurpose.CONTROL) -> {
                    sessions.show(open)
                }

                // 同一台设备只能有一个会话：先结束原来的，等对方空出来。它还在传文件时先问。
                else -> {
                    open.session?.requestLeave {
                        sessions.close(open)
                        scope.launch {
                            delay(SAME_PEER_GAP_MILLIS)
                            home.connect(request)
                        }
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
            connect(ConnectRequest(target, password = share.password))
        }
        // 在列表里选中一台设备：填进输入框（失败后可以直接再点一次），然后发起连接，进度在首页看。
        val openDevice: (DeviceEntry, ConnectPurpose) -> Unit = { entry, purpose ->
            if (entry.controllable && !home.status.inProgress && single == null) {
                destination = Destination.HOME
                remoteDraft = RemoteDraft.forDevice(entry)
                remoteDraft.target()?.let { connect(ConnectRequest(it, entry.supported(purpose), peerPlatform = entry.platform)) }
            }
        }
        // 桌面收起到后台（ADR-038）：看不到进度了，正在进行的连接随之取消，已经开着的控制窗口不受影响；有人等着确认时把窗口叫出来。
        val background = environment.background
        val windowShown = background?.windowShown?.collectAsState()?.value ?: true
        LaunchedEffect(background, settings.keepRunning, settingsLoaded) {
            if (settingsLoaded) background?.setKeepRunning(settings.keepRunning)
        }
        LaunchedEffect(windowShown) { if (!windowShown && home.status.inProgress) home.cancel() }
        LaunchedEffect(background, pendingApproval) { if (pendingApproval != null) background?.bringToFront() }
        // 系统的返回（Android、鸿蒙）：先回首页，再取消正在进行的连接；在首页空闲时交还系统，应用退到后台。会话页自己处理。
        val remoteShown = single != null
        BackHandler(enabled = hasSystemBack && !remoteShown && (destination != Destination.HOME || home.status.inProgress)) {
            if (destination != Destination.HOME) destination = Destination.HOME else home.cancel()
        }
        val everySession =
            sessions.windows.flatMap { it.tabs }.mapNotNull { it.session } + sessions.files.mapNotNull { it.session } +
                listOfNotNull(single)
        for (remote in everySession) {
            key(remote) {
                // 后台的标签没人看：帧率降到每秒一帧，切回来时编码器没停过，画面立刻接上。
                val shown = appWindows == null || sessions.isShown(remote)
                LaunchedEffect(shown, settings.qualityMode, settings.maxFps, settings.codecPreference) {
                    remote.link?.setQuality(settings.qualityMode, if (shown) settings.maxFps else BACKGROUND_FPS, settings.codecPreference)
                }
                val current = appWindows == null || sessions.isCurrent(remote)
                LaunchedEffect(current) { remote.link?.setClipboardActive(current) }
                // 只放正在用的那一台的声音；别的标签让对方停下，不占带宽。
                LaunchedEffect(current, settings.soundOn) { remote.link?.setAudioOn(current && settings.soundOn) }
                // 连上并知道走的是哪种链路后记进最近连接（docs/01 §8.3）。
                LaunchedEffect(Unit) {
                    val path =
                        remote.link
                            ?.state
                            ?.mapNotNull { (it as? LinkState.Connected)?.path }
                            ?.first() ?: return@LaunchedEffect
                    val deviceId = remote.knownDeviceId() ?: return@LaunchedEffect
                    val peer = remote.secure.peer
                    val name = peer.name.take(MAX_TRUSTED_NAME_LENGTH)
                    recentConnections =
                        services.recentConnections.record(RecentConnection(name, deviceId, path, nowMillis(), peer.platform))
                }
            }
        }
        val sound = SoundSwitch(settings.soundOn) { settings = settings.copy(soundOn = it) }
        // 触屏的会话页是全黑的，系统栏图标要用浅色。
        val blackout = remoteShown && touchRemote && single?.showFiles != true
        val followsSystem = settings.themeMode == ThemeMode.SYSTEM && !blackout
        LaunchedEffect(dark, blackout, followsSystem) { environment.onAppearanceChange?.invoke(dark || blackout, followsSystem) }
        // 手机与网页：对方结束会话或检测到篡改时回到首页并提示原因；本方断开直接回首页。
        LaunchedEffect(single) {
            val remote = single ?: return@LaunchedEffect
            val reason = remote.secure.ended.first { it != null } ?: return@LaunchedEffect
            single = null
            if (reason != CloseReason.LOCAL_HANGUP) home.report(home.endedStatus(remote, reason))
        }
        val endSession: () -> Unit = {
            single?.close()
            single = null
        }

        // 本机正在被别人控制的提示。
        val controlledBanners: @Composable () -> Unit = {
            controlledSession?.let { controlled ->
                ControlledBanner(
                    peerName = controlled.peer.name,
                    link = controlledLink,
                    filesOnly = controlled.granted.filesOnly,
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
            val filesPage = single?.request?.purpose == ConnectPurpose.FILES
            if (!remoteShown || filesPage) controlledBanners()
            Box(modifier = Modifier.weight(1f)) {
                val remote = single
                val localName = environment.deviceName ?: stringResource(environment.platform.label)
                if (remote != null && remote.request.purpose == ConnectPurpose.FILES) {
                    SessionFilesPage(remote, localName, environment.platform, hasSystemBack, onClose = endSession)
                } else if (remote != null) {
                    RemoteScreen(
                        session = remote,
                        qualityMode = settings.qualityMode,
                        onQualityModeChange = { settings = settings.copy(qualityMode = it) },
                        sound = sound,
                        onDisconnect = endSession,
                        hasSystemBack = hasSystemBack,
                        fullscreen = environment.fullscreen,
                        overlay = environment.pictureOverlay,
                        windowControlsWidth = environment.windowControlsWidth.dp,
                        localName = localName,
                        localPlatform = environment.platform,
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
                                    localName = localName,
                                    acceptsInput = environment.platform.capabilities.canAcceptInput,
                                    localStatus = localStatus,
                                    temporaryPassword = temporaryPassword,
                                    passwordPausedMinutes = rememberPausedMinutes(services.passwordPausedSeconds),
                                    clipboard = environment.clipboard,
                                    draft = remoteDraft,
                                    peerName = remoteDraft.peerName(devices),
                                    devices = devices,
                                    discoversLan = discoversLan,
                                    connectStatus = home.status,
                                    canTransfer = environment.files != null,
                                    actions =
                                        HomeActions(
                                            onDraftChange = { draft ->
                                                remoteDraft = draft
                                                home.clearResult()
                                            },
                                            onConnect = connect,
                                            onCancelConnect = home::cancel,
                                            onRefreshPassword = {
                                                if (sharing != null) {
                                                    sharingProcess.send(SharingCommand.RefreshPassword)
                                                } else {
                                                    services.refreshTemporaryPassword()
                                                }
                                            },
                                            onOpenDevice = openDevice,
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
                                    canTransfer = environment.files != null,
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
                                    unattended =
                                        services.permanentPasswordSet?.let { isSet ->
                                            val passwordSet by isSet.collectAsState()
                                            val keepAwakeFailed by services.keepAwakeFailed.collectAsState()
                                            UnattendedControls(
                                                passwordSet = passwordSet,
                                                blocked = controlledSession != null,
                                                onSetPassword = services::setPermanentPassword,
                                                onRemovePassword = services::removePermanentPassword,
                                                canKeepAwake = environment.keepAwake != null,
                                                keepAwakeFailed = keepAwakeFailed,
                                            )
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
                                                    updateAsked = manager.state.value is UpdateState.Available
                                                }
                                            }, onShow = { updateAsked = true })
                                        },
                                    modifier = contentModifier,
                                )
                            }
                        }
                    }
                }
            }
        }

        home.passwordPrompt?.let { PasswordDialog(it, onSubmit = home::authenticate, onDismiss = home::dismissPassword) }
        if (appWindows != null) {
            val windows =
                sessionWindows(
                    sessions,
                    devices,
                    environment,
                    dark,
                    fontFamily,
                    settings.qualityMode,
                    onQualityModeChange = { settings = settings.copy(qualityMode = it) },
                    sound = sound,
                    onShowMain = {
                        destination = Destination.HOME
                        appWindows.showMain()
                    },
                )
            SideEffect { appWindows.show(windows) }
            DisposableEffect(appWindows) { onDispose { appWindows.show(emptyList()) } }
        }
        // 自动检查到的，正在远程（无论哪一端）时不弹，免得打断。
        val quiet = single != null || !sessions.isEmpty || controlledSession != null
        if (updateAsked || (updatePrompt && !quiet)) {
            val closePrompt = {
                updateAsked = false
                updatePrompt = false
            }
            val uriHandler = LocalUriHandler.current
            UpdateDialog(
                updateState,
                environment.platform,
                UpdateInterrupts(
                    controlled = controlledSession != null,
                    trusted = controlledSession?.let { services.trusts(it) } == true,
                    requireApproval = settings.requireApproval,
                    controlling = sessions.live.isNotEmpty(),
                ),
                onStart = { updates?.start() },
                onOpenPage = {
                    uriHandler.openUri(it)
                    closePrompt()
                },
                onCancelDownload = { updates?.cancel() },
                onSkip = {
                    settings = settings.copy(skippedUpdate = it.version.toString())
                    closePrompt()
                },
                onDismiss = closePrompt,
            )
        }
        pendingApproval?.let { pending -> ApprovalDialog(pending, environment.platform) }
    }
}

/** 用密码连接还要暂停几分钟（向上取整）；[seconds] 只在开始与结束时变，中间的倒数在这里做。 */
@Composable
private fun rememberPausedMinutes(seconds: StateFlow<Int>): Int {
    val total by seconds.collectAsState()
    var minutes by remember { mutableIntStateOf(0) }
    LaunchedEffect(total) {
        val started = TimeSource.Monotonic.markNow()
        do {
            val left = total - started.elapsedNow().inWholeSeconds.toInt()
            minutes = if (left <= 0) 0 else (left + 59) / 60
            delay(10_000)
        } while (left > 0)
    }
    return minutes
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
