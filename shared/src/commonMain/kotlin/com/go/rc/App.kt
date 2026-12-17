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
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.capabilities
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.handshake.HandshakeOutcome
import com.go.rc.core.session.handshake.HandshakeStage
import com.go.rc.core.session.handshake.SecureSession
import com.go.rc.core.session.link.PeerLink
import com.go.rc.core.signal.LookupResult
import com.go.rc.data.RecentConnection
import com.go.rc.ui.connect.PasswordDialog
import com.go.rc.ui.controlled.ApprovalDialog
import com.go.rc.ui.controlled.ControlledBanner
import com.go.rc.ui.devices.DevicesScreen
import com.go.rc.ui.home.HomeScreen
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
 */
@Composable
fun App(environment: AppEnvironment) {
    val services = remember(environment) { AppServices(environment) }
    DisposableEffect(services) { onDispose { services.close() } }
    val canBeControlled = environment.platform.capabilities.canShareScreen

    GoRcTheme {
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
        var connectStatus by remember { mutableStateOf<ConnectStatus>(ConnectStatus.Idle) }
        var passwordPrompt by remember { mutableStateOf<PasswordPrompt?>(null) }
        var connectJob by remember { mutableStateOf<Job?>(null) }
        val scope = rememberCoroutineScope()
        // docs/01 §7.2：查找对方 → 输入临时密码 → SPAKE2+ 握手 → 等待对方接受 → 进入会话页。
        val connect: (ConnectRequest) -> Unit = connect@{ request ->
            val target = DeviceId.parse(request.deviceIdText)
            if (target == null || connectStatus.inProgress) return@connect
            when {
                !services.canConnect -> {
                    connectStatus = ConnectStatus.Unsupported
                }

                else -> {
                    connectStatus = ConnectStatus.Resolving
                    connectJob =
                        scope.launch {
                            connectStatus =
                                when (val result = services.lookup(target)) {
                                    is LookupResult.Online -> {
                                        val publicKey = result.publicKey
                                        if (publicKey == null) {
                                            ConnectStatus.Failed
                                        } else {
                                            passwordPrompt = PasswordPrompt(request, target, publicKey)
                                            ConnectStatus.Idle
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
                }
            }
        }
        val authenticate: (PasswordPrompt, String) -> Unit = { prompt, password ->
            passwordPrompt = null
            connectStatus = ConnectStatus.Authenticating
            connectJob =
                scope.launch {
                    val outcome =
                        services.connect(prompt.target, prompt.publicKey, password, prompt.request.viewOnly) { stage ->
                            // 握手在后台线程回调进度，切回界面协程再改状态。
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
                    connectStatus =
                        when (outcome) {
                            is HandshakeOutcome.Established -> {
                                session = RemoteSession(prompt.request, outcome.session, services.openLink(outcome.session))
                                ConnectStatus.Idle
                            }

                            is HandshakeOutcome.Failed -> {
                                ConnectStatus.Ended(outcome.reason, outcome.rejectReason, outcome.retryAfterSeconds)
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
                    onDisconnect = { scope.launch { controlled.close() } },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                if (activeSession != null) {
                    RemoteScreen(
                        request = activeSession.request,
                        safetyNumber = activeSession.secure.safetyNumber,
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
                                        recentConnections = recentConnections,
                                        connectStatus = connectStatus,
                                        onConnect = connect,
                                        onCancelConnect = cancelConnect,
                                        onInputChange = { if (!connectStatus.inProgress) connectStatus = ConnectStatus.Idle },
                                        modifier = contentModifier,
                                    )
                                }

                                Destination.DEVICES -> {
                                    DevicesScreen(recentConnections, modifier = contentModifier)
                                }

                                Destination.SETTINGS -> {
                                    SettingsScreen(
                                        settings,
                                        services.engine,
                                        onRunSelfTest = services::runConnectionSelfTest,
                                        onChange = { settings = it },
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
                deviceIdText = prompt.request.deviceIdText,
                onSubmit = { password -> authenticate(prompt, password) },
                onDismiss = { passwordPrompt = null },
            )
        }
        pendingApproval?.let { pending -> ApprovalDialog(pending) }
    }
}

/** 查到对方在线后等待输入密码：[publicKey] 为服务器登记的对方身份公钥（base64url），握手时绑定身份。 */
private class PasswordPrompt(
    val request: ConnectRequest,
    val target: DeviceId,
    val publicKey: String,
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
