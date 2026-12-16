package com.go.rc

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import com.go.rc.core.model.capabilities
import com.go.rc.core.signal.LookupResult
import com.go.rc.data.RecentConnection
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
import kotlinx.coroutines.delay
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
        var session by remember { mutableStateOf<ConnectRequest?>(null) }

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
        var connectStatus by remember { mutableStateOf<ConnectStatus>(ConnectStatus.Idle) }
        val scope = rememberCoroutineScope()
        // docs/01 §7.2：先查对方是否在线，在线才进入会话；密码与握手在 B3 接入。
        val connect: (ConnectRequest) -> Unit = { request ->
            val target = DeviceId.parse(request.deviceIdText)
            if (target != null && connectStatus != ConnectStatus.Resolving) {
                connectStatus = ConnectStatus.Resolving
                scope.launch {
                    connectStatus =
                        when (services.lookup(target)) {
                            is LookupResult.Online -> {
                                session = request
                                ConnectStatus.Idle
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

        val activeSession = session
        if (activeSession != null) {
            RemoteScreen(
                request = activeSession,
                qualityMode = settings.qualityMode,
                onQualityModeChange = { settings = settings.copy(qualityMode = it) },
                onDisconnect = { session = null },
            )
        } else {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                AdaptiveNavigation(destination = destination, onDestinationChange = { destination = it }) { contentModifier ->
                    when (destination) {
                        Destination.HOME -> {
                            HomeScreen(
                                canBeControlled = canBeControlled,
                                localStatus = localStatus,
                                recentConnections = recentConnections,
                                connectStatus = connectStatus,
                                onConnect = connect,
                                onInputChange = { if (connectStatus != ConnectStatus.Resolving) connectStatus = ConnectStatus.Idle },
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
