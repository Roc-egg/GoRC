package com.go.rc

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LookupResult
import com.go.rc.data.ConnectionShareText
import com.go.rc.data.RecentConnection
import com.go.rc.data.TrustedHost
import com.go.rc.ui.connect.PasswordDialog
import com.go.rc.ui.controlled.ApprovalDialog
import com.go.rc.ui.controlled.ControlledBanner
import com.go.rc.ui.devices.DevicesScreen
import com.go.rc.ui.home.HomeScreen
import com.go.rc.ui.home.RemoteDraft
import com.go.rc.ui.home.connectHint
import com.go.rc.ui.remote.RemoteScreen
import com.go.rc.ui.settings.SettingsScreen
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.ic_nav_devices
import gorc.shared.generated.resources.ic_nav_remote
import gorc.shared.generated.resources.ic_nav_settings
import gorc.shared.generated.resources.nav_devices
import gorc.shared.generated.resources.nav_home
import gorc.shared.generated.resources.nav_settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** 一级页面。 */
private enum class Destination(
    val label: StringResource,
    val icon: DrawableResource,
) {
    HOME(Res.string.nav_home, Res.drawable.ic_nav_remote),
    DEVICES(Res.string.nav_devices, Res.drawable.ic_nav_devices),
    SETTINGS(Res.string.nav_settings, Res.drawable.ic_nav_settings),
}

/** 宽度达到该值时改用侧边导航栏（Material 3 的 Expanded 断点）。 */
private val ExpandedWidth = 840.dp

/** 设置连续改动（如逐字输入服务器地址）时，停顿这么久才写盘一次。 */
private const val SETTINGS_SAVE_DEBOUNCE_MILLIS = 300L

/** 服务器地址或“仅局域网”改动后，停顿这么久才重连，逐字输入地址时不必每个字符都发起连接。 */
private const val SIGNAL_APPLY_DEBOUNCE_MILLIS = 800L

/**
 * 六端共享的应用根界面；各平台宿主只负责创建窗口，并把平台与应用目录通过 [environment] 传进来。
 * [fontFamily] 只有 Web 传入（随应用打包的中文字体，见 WebApp）。
 */
@Composable
fun App(
    environment: AppEnvironment,
    fontFamily: FontFamily? = null,
) {
    val services = remember(environment) { AppServices(environment) }
    DisposableEffect(services) { onDispose { services.close() } }
    val canBeControlled = services.canBeControlled
    val controlledHost = environment.controlledHost
    val inputEnabled = controlledHost?.inputEnabled?.collectAsState()?.value ?: true

    GoRcTheme(fontFamily = fontFamily) {
        var destination by remember { mutableStateOf(Destination.HOME) }
        var settings by remember { mutableStateOf(AppSettings()) }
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
        }
        // 设置读完后立即连接信令服务器；之后的改动停顿一会儿再生效。
        var signalApplied by remember { mutableStateOf(false) }
        LaunchedEffect(services, settings.signalServer, settings.lanOnly, settingsLoaded) {
            if (!settingsLoaded) return@LaunchedEffect
            if (signalApplied) delay(SIGNAL_APPLY_DEBOUNCE_MILLIS)
            services.applySignalSettings(settings)
            signalApplied = true
        }
        val localStatus by services.localDeviceStatus.collectAsState()
        val temporaryPassword by services.temporaryPassword.collectAsState()
        val pendingApproval by services.pendingApproval.collectAsState()
        val controlledSession by services.controlledSession.collectAsState()
        val controlledLink by services.controlledLink.collectAsState()
        // 没有连接时的状态：不能发起连接的网页一直显示原因，改动输入框也不清掉。
        val idleStatus = if (environment.secureContext) ConnectStatus.Idle else ConnectStatus.InsecurePage
        var connectStatus by remember { mutableStateOf(idleStatus) }
        var passwordPrompt by remember { mutableStateOf<PasswordPrompt?>(null) }
        var connectJob by remember { mutableStateOf<Job?>(null) }
        // 被控端的局域网发现与直连随设置开关（ADR-024）。
        LaunchedEffect(services, settings.lanDirect, settingsLoaded) {
            if (settingsLoaded) services.applyLanSettings(settings)
        }
        // “被控时需要我确认”（docs/03 §8）；设置读完之前按“需要确认”处理。
        LaunchedEffect(services, settings.requireApproval, settingsLoaded) {
            if (settingsLoaded) services.applySecuritySettings(settings)
        }
        val lanDevices by services.lanDevices.collectAsState()
        val trustedDevices by services.trustedDevices.collectAsState()
        var remoteDraft by remember { mutableStateOf(RemoteDraft()) }
        val scope = rememberCoroutineScope()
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
        val finishTrusted: (ConnectRequest, Route, HandshakeOutcome) -> ConnectStatus = { request, route, outcome ->
            val refused = (outcome as? HandshakeOutcome.Failed)?.rejectReason
            if (refused == RejectReason.NOT_TRUSTED || refused == RejectReason.NOT_ALLOWED) {
                passwordPrompt = PasswordPrompt(request, route, trustRefused = true)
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
                                services.connect(deviceId, publicKey, Credential.Password(password), request.viewOnly, onStage),
                            )
                        }

                        trustedHost != null -> {
                            connectStatus = ConnectStatus.Authenticating
                            finishTrusted(
                                request,
                                Route.Relay(deviceId, publicKey),
                                services.connect(deviceId, publicKey, Credential.Trusted(trustedHost), request.viewOnly, onStage),
                            )
                        }

                        else -> {
                            passwordPrompt = PasswordPrompt(request, Route.Relay(deviceId, publicKey))
                            ConnectStatus.Idle
                        }
                    }
                }

                LookupResult.Offline, LookupResult.TimedOut -> {
                    ConnectStatus.PeerOffline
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
                    finishTrusted(request, direct.first, direct.second)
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
            if (connectStatus.inProgress) return@connect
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
            val password = request.password
            connectStatus = ConnectStatus.Resolving
            connectJob =
                scope.launch {
                    connectStatus =
                        when {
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
                                    services.connect(route.deviceId, route.publicKey, credential, prompt.request.viewOnly, onStage),
                                )
                            }

                            is Route.Lan -> {
                                runLan(prompt.request, route, password)
                            }
                        }
                }
        }
        val cancelConnect: () -> Unit = {
            connectJob?.cancel()
            connectJob = null
            connectStatus = ConnectStatus.Idle
        }

        val activeSession = session
        // 会话中切换画质（docs/01 §6.3）：档位、帧率上限或编码偏好变化时发给被控端，进入会话时先发一次。
        LaunchedEffect(activeSession?.link, settings.qualityMode, settings.maxFps, settings.codecPreference) {
            activeSession?.link?.setQuality(settings.qualityMode, settings.maxFps, settings.codecPreference)
        }
        // 对方结束会话或检测到篡改时回到首页并提示原因；本方断开直接回首页。
        LaunchedEffect(activeSession) {
            val remote = activeSession ?: return@LaunchedEffect
            val reason = remote.secure.ended.first { it != null }
            session = null
            if (reason != CloseReason.LOCAL_HANGUP && reason != null) connectStatus = ConnectStatus.Ended(reason)
        }

        Column(modifier = Modifier.fillMaxSize()) {
            controlledSession?.let { controlled ->
                ControlledBanner(
                    peerName = controlled.peer.name,
                    link = controlledLink,
                    developmentLaunch = environment.developmentLaunch,
                    host = controlledHost,
                    onDisconnect = { scope.launch { controlled.close() } },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                if (activeSession != null) {
                    RemoteScreen(
                        request = activeSession.request,
                        safetyNumber = activeSession.secure.safetyNumber,
                        remotePlatform = activeSession.secure.peer.platform,
                        viewOnly = SessionPermission.CONTROL_INPUT !in activeSession.secure.granted,
                        link = activeSession.link,
                        qualityMode = settings.qualityMode,
                        onQualityModeChange = { settings = settings.copy(qualityMode = it) },
                        onDisconnect = {
                            session = null
                            scope.launch { activeSession.secure.close() }
                        },
                    )
                } else {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AdaptiveNavigation(destination = destination, onDestinationChange = { destination = it }) { contentModifier ->
                            when (destination) {
                                Destination.HOME -> {
                                    HomeScreen(
                                        canBeControlled = canBeControlled,
                                        localStatus = localStatus,
                                        temporaryPassword = temporaryPassword,
                                        onRefreshPassword = services::refreshTemporaryPassword,
                                        clipboard = environment.clipboard,
                                        draft = remoteDraft,
                                        onDraftChange = { draft ->
                                            remoteDraft = draft
                                            if (!connectStatus.inProgress) connectStatus = idleStatus
                                        },
                                        lanDevices = lanDevices,
                                        trustedHosts = trustedDevices.hosts,
                                        recentConnections = recentConnections,
                                        connectStatus = connectStatus,
                                        onConnect = connect,
                                        onCancelConnect = cancelConnect,
                                        modifier = contentModifier,
                                        hint = connectHint(environment, localStatus.connection),
                                        onEnableInput = controlledHost?.takeIf { !inputEnabled }?.let { it::openInputSettings },
                                    )
                                }

                                Destination.DEVICES -> {
                                    DevicesScreen(
                                        lanDevices = lanDevices,
                                        trustedHosts = trustedDevices.hosts,
                                        recentConnections = recentConnections,
                                        // 直接发起连接，进度与失败原因显示在首页。
                                        onConnectTrusted = { host, viewOnly ->
                                            destination = Destination.HOME
                                            connect(ConnectRequest(ConnectTarget.Trusted(host), viewOnly))
                                        },
                                        onForgetTrusted = services::forgetHost,
                                        // 选中后回首页填好，由用户选“远程控制”或“仅查看”。
                                        onSelectLanDevice = { device ->
                                            remoteDraft = RemoteDraft.forDevice(device)
                                            destination = Destination.HOME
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
                                        // 不能被控的平台没有需要确认的连接，不显示“安全”分组。
                                        trustedControllers = trustedDevices.controllers.takeIf { canBeControlled },
                                        onRevokeController = { services.revokeController(it.publicKey) },
                                        systemAsksForScreen = controlledHost != null,
                                        modifier = contentModifier,
                                    )
                                }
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
        pendingApproval?.let { pending -> ApprovalDialog(pending) }
    }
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
)

/** 窄屏用底部导航栏，宽屏（平板横屏、桌面、浏览器）用侧边导航栏。 */
@Composable
private fun AdaptiveNavigation(
    destination: Destination,
    onDestinationChange: (Destination) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        if (maxWidth >= ExpandedWidth) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail {
                    Destination.entries.forEach { item ->
                        NavigationRailItem(
                            selected = item == destination,
                            onClick = { onDestinationChange(item) },
                            icon = { Icon(painterResource(item.icon), contentDescription = null) },
                            label = { Text(stringResource(item.label)) },
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f)) { content(Modifier.fillMaxSize()) }
            }
        } else {
            Scaffold(
                bottomBar = {
                    NavigationBar {
                        Destination.entries.forEach { item ->
                            NavigationBarItem(
                                selected = item == destination,
                                onClick = { onDestinationChange(item) },
                                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                                label = { Text(stringResource(item.label)) },
                            )
                        }
                    }
                },
            ) { padding -> content(Modifier.fillMaxSize().padding(padding)) }
        }
    }
}
