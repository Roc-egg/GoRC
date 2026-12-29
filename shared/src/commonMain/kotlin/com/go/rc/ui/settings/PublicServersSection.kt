package com.go.rc.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.core.signal.PublicLinkState
import com.go.rc.core.signal.PublicMeetingServer
import com.go.rc.core.signal.PublicRegion
import com.go.rc.core.signal.PublicServer
import com.go.rc.core.signal.PublicServers
import com.go.rc.core.signal.PublicStunServer
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.settings_public_check
import gorc.shared.generated.resources.settings_public_checking
import gorc.shared.generated.resources.settings_public_connecting
import gorc.shared.generated.resources.settings_public_hint
import gorc.shared.generated.resources.settings_public_latency
import gorc.shared.generated.resources.settings_public_meeting
import gorc.shared.generated.resources.settings_public_meeting_hint
import gorc.shared.generated.resources.settings_public_no_stun
import gorc.shared.generated.resources.settings_public_region_china
import gorc.shared.generated.resources.settings_public_region_europe
import gorc.shared.generated.resources.settings_public_region_global
import gorc.shared.generated.resources.settings_public_stun
import gorc.shared.generated.resources.settings_public_stun_hint
import gorc.shared.generated.resources.settings_public_title
import gorc.shared.generated.resources.settings_public_unreachable
import gorc.shared.generated.resources.settings_public_unused
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** 设置页显示公共服务器需要的东西：在用的连接状态，以及用户点“检测”时逐个量往返（连不上返回 null）。 */
internal class PublicServerControls(
    val links: StateFlow<Map<String, PublicLinkState>>,
    val probeMeeting: suspend (PublicMeetingServer) -> Long?,
    val probeStun: suspend (PublicStunServer) -> Long?,
)

/** 检测结果：还没出结果时只显示“检测中”。 */
private sealed interface Probe {
    data object Running : Probe

    data class Done(
        val millis: Long?,
    ) : Probe
}

/**
 * 公共服务器（docs/01 §8.5、ADR-040）：列出能用的第三方服务器，用不用、用哪几个由用户勾选，默认都不勾。
 * 填了自己的服务器时用不上，说明原因，勾选仍然保留。
 */
@Composable
internal fun PublicServersOptions(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    controls: PublicServerControls,
) {
    val scope = rememberCoroutineScope()
    val links by controls.links.collectAsState()
    val probes = remember { mutableStateMapOf<String, Probe>() }
    var checking by remember { mutableStateOf(false) }
    val available = !settings.lanOnly
    // 有自己的服务器时不会连公共服务器，写清楚，免得以为两边都在用。
    val overridden = available && settings.publicMeeting.isNotEmpty() && !settings.usesPublicServers
    Column(
        modifier = Modifier.fillMaxWidth().alpha(if (available) 1f else 0.45f),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(Res.string.settings_public_title),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            TextAction(
                stringResource(if (checking) Res.string.settings_public_checking else Res.string.settings_public_check),
                enabled = available && !checking,
                onClick = {
                    checking = true
                    scope.launch {
                        val meeting =
                            PublicServers.meeting.map { server ->
                                launch { probes.measure(server) { controls.probeMeeting(server) } }
                            }
                        val stun = PublicServers.stun.map { server -> launch { probes.measure(server) { controls.probeStun(server) } } }
                        (meeting + stun).forEach { it.join() }
                        checking = false
                    }
                },
            )
        }
        HintText(stringResource(Res.string.settings_public_hint))
        if (overridden) HintText(stringResource(Res.string.settings_public_unused), color = MaterialTheme.colorScheme.primary)
        ServerGroup(stringResource(Res.string.settings_public_meeting), stringResource(Res.string.settings_public_meeting_hint)) {
            PublicServers.meeting.forEach { server ->
                ServerRow(
                    server,
                    selected = server.id in settings.publicMeeting,
                    enabled = available,
                    status = statusText(links[server.id], probes[server.key]),
                    onToggle = { onChange(settings.toggleMeeting(server.id)) },
                )
            }
        }
        ServerGroup(stringResource(Res.string.settings_public_stun), stringResource(Res.string.settings_public_stun_hint)) {
            PublicServers.stun.forEach { server ->
                ServerRow(
                    server,
                    selected = server.id in settings.publicStun,
                    enabled = available,
                    status = statusText(null, probes[server.key]),
                    onToggle = { onChange(settings.toggleStun(server.id)) },
                )
            }
            if (settings.usesPublicServers && PublicServers.stun(settings.publicStun).isEmpty()) {
                HintText(stringResource(Res.string.settings_public_no_stun), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** 牵线与 STUN 的 id 各自独立，合在一张表里要分开。 */
private val PublicServer.key: String get() = (if (this is PublicMeetingServer) "meeting:" else "stun:") + id

private suspend fun MutableMap<String, Probe>.measure(
    server: PublicServer,
    probe: suspend () -> Long?,
) {
    this[server.key] = Probe.Running
    this[server.key] = Probe.Done(probe())
}

@Composable
private fun ServerGroup(
    title: String,
    hint: String,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        HintText(hint, modifier = Modifier.padding(bottom = 4.dp))
        content()
    }
}

/** 一个服务器：勾选框、名称与地区，右边是状态或检测结果。整行都能点。 */
@Composable
private fun ServerRow(
    server: PublicServer,
    selected: Boolean,
    enabled: Boolean,
    status: Pair<String, Color>?,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
                .heightIn(min = 42.dp)
                .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val box = RoundedCornerShape(7.dp)
        Box(
            modifier =
                Modifier
                    .size(21.dp)
                    .clip(box)
                    .then(
                        if (selected) {
                            Modifier.background(
                                AccentGradient,
                            )
                        } else {
                            Modifier.border(1.6.dp, MaterialTheme.colorScheme.outline, box)
                        },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) LineIcon(Res.drawable.ic_check, contentDescription = null, size = 15.dp, tint = Color.White)
        }
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(server.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            HintText(regionText(server.region))
        }
        if (status != null) Text(status.first, style = MaterialTheme.typography.bodySmall, color = status.second, maxLines = 1)
    }
}

/** 在用的连接以实际状态为准，其余显示最近一次检测的结果；都没有时不显示。颜色之外还有文字，不只靠颜色区分。 */
@Composable
private fun statusText(
    link: PublicLinkState?,
    probe: Probe?,
): Pair<String, Color>? {
    val good = GoRcTheme.palette.lan
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    val bad = MaterialTheme.colorScheme.error
    return when {
        link is PublicLinkState.Online -> stringResource(Res.string.settings_public_latency, link.roundTripMillis) to good
        link == PublicLinkState.Connecting -> stringResource(Res.string.settings_public_connecting) to neutral
        link == PublicLinkState.Offline -> stringResource(Res.string.settings_public_unreachable) to bad
        probe == Probe.Running -> stringResource(Res.string.settings_public_checking) to neutral
        probe is Probe.Done && probe.millis != null -> stringResource(Res.string.settings_public_latency, probe.millis) to good
        probe is Probe.Done -> stringResource(Res.string.settings_public_unreachable) to bad
        else -> null
    }
}

@Composable
private fun regionText(region: PublicRegion): String =
    stringResource(
        when (region) {
            PublicRegion.CHINA -> Res.string.settings_public_region_china
            PublicRegion.EUROPE -> Res.string.settings_public_region_europe
            PublicRegion.GLOBAL -> Res.string.settings_public_region_global
        },
    )
