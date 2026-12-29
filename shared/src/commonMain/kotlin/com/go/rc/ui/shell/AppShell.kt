package com.go.rc.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.ServerConnection
import com.go.rc.ui.components.GoRcLogo
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.card
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.theme.pageWash
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.app_name
import gorc.shared.generated.resources.home_status_connecting
import gorc.shared.generated.resources.home_status_invalid_server
import gorc.shared.generated.resources.home_status_lan_only
import gorc.shared.generated.resources.home_status_not_configured
import gorc.shared.generated.resources.home_status_offline
import gorc.shared.generated.resources.home_status_online
import gorc.shared.generated.resources.home_status_online_public
import gorc.shared.generated.resources.ic_chevron_right
import gorc.shared.generated.resources.ic_link
import gorc.shared.generated.resources.ic_monitor
import gorc.shared.generated.resources.ic_sliders
import gorc.shared.generated.resources.nav_devices
import gorc.shared.generated.resources.nav_home
import gorc.shared.generated.resources.nav_settings
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 一级页面。 */
internal enum class Destination(
    val label: StringResource,
    val icon: DrawableResource,
) {
    HOME(Res.string.nav_home, Res.drawable.ic_link),
    DEVICES(Res.string.nav_devices, Res.drawable.ic_monitor),
    SETTINGS(Res.string.nav_settings, Res.drawable.ic_sliders),
}

/** 宽度达到该值时导航放在顶部，否则用底部导航栏（docs/05 §4 的宽屏断点）。 */
private val ExpandedWidth = 840.dp

/**
 * 页面外壳（docs/01 §8）：宽屏顶部一条——图标与名称、三个页面、服务器连接状态；窄屏顶部只留标题，导航在底部。
 * [windowControlsWidth] 为左上角被系统窗口按钮占用的宽度（macOS 的应用内容一直铺到标题栏下面）。
 */
@Composable
internal fun AppShell(
    destination: Destination,
    onDestinationChange: (Destination) -> Unit,
    connection: ServerConnection,
    /** 经第三方公共服务器牵线（ADR-040）：状态文字写明，不让人以为连的是自己的服务器。 */
    publicServers: Boolean,
    windowControlsWidth: Dp,
    content: @Composable (Modifier) -> Unit,
) {
    // 没配置或填错了服务器时，点状态直接去设置里改。
    val onStatusClick =
        { onDestinationChange(Destination.SETTINGS) }.takeIf {
            connection == ServerConnection.NOT_CONFIGURED || connection == ServerConnection.INVALID_ADDRESS
        }
    BoxWithConstraints(modifier = Modifier.fillMaxSize().pageWash()) {
        val top = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        if (maxWidth >= ExpandedWidth) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = top.fillMaxWidth().height(56.dp).padding(start = windowControlsWidth + 24.dp, end = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 两侧等宽，中间的导航才在窗口正中；左边已经让出了窗口按钮，右边补上同样的宽度。
                    Box(modifier = Modifier.weight(1f)) { Brand() }
                    TopNavigation(destination, onDestinationChange)
                    Box(modifier = Modifier.weight(1f).padding(start = windowControlsWidth), contentAlignment = Alignment.CenterEnd) {
                        ConnectionLabel(connection, publicServers, onStatusClick)
                    }
                }
                content(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = top.fillMaxWidth().height(50.dp).padding(start = windowControlsWidth + 20.dp, end = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (destination == Destination.HOME) {
                            Brand()
                        } else {
                            Text(
                                stringResource(destination.label),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    ConnectionLabel(connection, publicServers, onStatusClick)
                }
                // 软键盘弹出时收起底部导航，把高度留给正在填的输入框，否则导航会浮在键盘上面。
                val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val sides = if (typing) WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom else WindowInsetsSides.Horizontal
                content(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(sides)),
                )
                if (!typing) BottomNavigation(destination, onDestinationChange)
            }
        }
    }
}

@Composable
private fun Brand() {
    Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        GoRcLogo()
        Text(stringResource(Res.string.app_name), style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

/** 服务器连接状态（docs/01 §8.1）：圆点加文字，颜色不是唯一的区分。 */
@Composable
private fun ConnectionLabel(
    connection: ServerConnection,
    publicServers: Boolean,
    onClick: (() -> Unit)?,
) {
    val label =
        when (connection) {
            ServerConnection.ONLINE -> if (publicServers) Res.string.home_status_online_public else Res.string.home_status_online
            ServerConnection.CONNECTING -> Res.string.home_status_connecting
            ServerConnection.OFFLINE -> Res.string.home_status_offline
            ServerConnection.NOT_CONFIGURED -> Res.string.home_status_not_configured
            ServerConnection.LAN_ONLY -> Res.string.home_status_lan_only
            ServerConnection.INVALID_ADDRESS -> Res.string.home_status_invalid_server
        }
    val palette = GoRcTheme.palette
    val color =
        when (connection) {
            ServerConnection.ONLINE, ServerConnection.LAN_ONLY -> palette.lan
            ServerConnection.CONNECTING -> palette.relay
            ServerConnection.OFFLINE, ServerConnection.INVALID_ADDRESS -> MaterialTheme.colorScheme.error
            ServerConnection.NOT_CONFIGURED -> MaterialTheme.colorScheme.outline
        }
    Row(
        modifier =
            Modifier
                .clip(CircleShape)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = if (onClick != null) 10.dp else 0.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onClick != null) {
            LineIcon(Res.drawable.ic_chevron_right, null, size = 14.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TopNavigation(
    destination: Destination,
    onChange: (Destination) -> Unit,
) {
    Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Destination.entries.forEach { item ->
            val selected = item == destination
            Box(
                modifier =
                    Modifier
                        .then(
                            when {
                                !selected -> Modifier
                                GoRcTheme.palette.dark -> Modifier.background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                                else -> Modifier.card(CircleShape)
                            },
                        ).clip(CircleShape)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onChange(item) })
                        .height(36.dp)
                        .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(item.label),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BottomNavigation(
    destination: Destination,
    onChange: (Destination) -> Unit,
) {
    val shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .shadow(10.dp, shape)
                .background(MaterialTheme.colorScheme.surface, shape)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .height(64.dp)
                .selectableGroup(),
    ) {
        Destination.entries.forEach { item ->
            val selected = item == destination
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .height(64.dp)
                        .clip(shape)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onChange(item) }),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(54.dp, 28.dp)
                            .clip(CircleShape)
                            .then(
                                if (selected) {
                                    Modifier.background(
                                        AccentGradient,
                                    )
                                } else {
                                    Modifier.background(Color.Transparent, RectangleShape)
                                },
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    LineIcon(
                        item.icon,
                        contentDescription = null,
                        tint = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HintText(
                    stringResource(item.label),
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
