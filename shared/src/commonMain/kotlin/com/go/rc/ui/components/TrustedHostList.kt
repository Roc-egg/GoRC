package com.go.rc.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.TrustedHost
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.trusted_nearby
import gorc.shared.generated.resources.trusted_remove
import org.jetbrains.compose.resources.stringResource

/**
 * 信任了本机的设备（docs/01 §7.3、§8.3）：点“远程控制”直接发起连接，不用输入地址和密码。[enabled] 为 false 时（正在连接）按钮置灰。
 * [onForget] 不为 null（设备页）时还显示“仅查看”与“移除”；首页只留“远程控制”，窄屏上也放得下。
 */
@Composable
internal fun TrustedHostList(
    hosts: List<TrustedHost>,
    lanDevices: List<LanDevice>,
    enabled: Boolean,
    onConnect: (host: TrustedHost, viewOnly: Boolean) -> Unit,
    onForget: ((TrustedHost) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        hosts.forEach { host ->
            if (onForget == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TrustedHostText(host, lanDevices, Modifier.weight(1f))
                    Button(onClick = { onConnect(host, false) }, enabled = enabled) { Text(stringResource(Res.string.home_action_control)) }
                }
            } else {
                TrustedHostActions(host, lanDevices, enabled, onConnect, onForget)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrustedHostActions(
    host: TrustedHost,
    lanDevices: List<LanDevice>,
    enabled: Boolean,
    onConnect: (host: TrustedHost, viewOnly: Boolean) -> Unit,
    onForget: (TrustedHost) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TrustedHostText(host, lanDevices, Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onConnect(host, false) }, enabled = enabled) { Text(stringResource(Res.string.home_action_control)) }
            OutlinedButton(onClick = { onConnect(host, true) }, enabled = enabled) { Text(stringResource(Res.string.home_action_view)) }
            TextButton(onClick = { onForget(host) }) { Text(stringResource(Res.string.trusted_remove)) }
        }
    }
}

/** 名称、平台与能认出它的一项：在局域网里就写明，否则显示设备码或上次的地址。 */
@Composable
private fun TrustedHostText(
    host: TrustedHost,
    lanDevices: List<LanDevice>,
    modifier: Modifier,
) {
    val nearby = lanDevices.any { it.fingerprint == host.fingerprint }
    val location = if (nearby) stringResource(Res.string.trusted_nearby) else host.deviceId?.formatted() ?: host.lanAddress
    Column(modifier = modifier) {
        Text(host.name, style = MaterialTheme.typography.bodyLarge)
        Text(
            listOfNotNull(stringResource(host.platform.label), location).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
