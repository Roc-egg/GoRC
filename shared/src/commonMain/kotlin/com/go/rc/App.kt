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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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

/** 六端共享的应用根界面；各平台宿主只负责创建窗口并调用它。 */
@Composable
fun App() {
    GoRcTheme {
        var destination by remember { mutableStateOf(Destination.HOME) }
        var settings by remember { mutableStateOf(AppSettings()) }
        var session by remember { mutableStateOf<ConnectRequest?>(null) }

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
                        Destination.HOME -> HomeScreen(onConnect = { session = it }, modifier = contentModifier)
                        Destination.DEVICES -> DevicesScreen(modifier = contentModifier)
                        Destination.SETTINGS -> SettingsScreen(settings, onChange = { settings = it }, modifier = contentModifier)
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
