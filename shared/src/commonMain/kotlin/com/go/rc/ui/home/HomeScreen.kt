package com.go.rc.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.model.DeviceId
import com.go.rc.data.RecentConnection
import com.go.rc.ui.components.RecentConnectionList
import com.go.rc.ui.components.SectionCard
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.home_connect_failed
import gorc.shared.generated.resources.home_connect_not_connected
import gorc.shared.generated.resources.home_connect_peer_offline
import gorc.shared.generated.resources.home_connect_resolving
import gorc.shared.generated.resources.home_local_device_id
import gorc.shared.generated.resources.home_local_password
import gorc.shared.generated.resources.home_local_title
import gorc.shared.generated.resources.home_recent_title
import gorc.shared.generated.resources.home_remote_id_invalid
import gorc.shared.generated.resources.home_remote_id_label
import gorc.shared.generated.resources.home_remote_title
import gorc.shared.generated.resources.home_status_connecting
import gorc.shared.generated.resources.home_status_invalid_server
import gorc.shared.generated.resources.home_status_lan_only
import gorc.shared.generated.resources.home_status_not_configured
import gorc.shared.generated.resources.home_status_offline
import gorc.shared.generated.resources.home_status_online
import org.jetbrains.compose.resources.stringResource

/** 首页两栏并排显示的最小宽度。 */
private val TwoPaneWidth = 720.dp

/** 只有一栏时的最大宽度，宽屏上不把输入框拉得过长。 */
private val SinglePaneMaxWidth = 560.dp

/**
 * 首页（docs/01-product-design.md §8.1）：左侧“允许控制本机”展示设备码、临时密码与服务器连接状态，右侧输入对方设备码发起连接。
 *
 * 本机不能被控（[canBeControlled] 为 false：Web，以及 V1.0 的鸿蒙，ADR-021）时只显示右侧栏。
 * [onConnect] 由调用方先查对方是否在线（[connectStatus] 反映查找进度与失败原因），[onInputChange] 用于清掉上次的失败提示。
 */
@Composable
internal fun HomeScreen(
    canBeControlled: Boolean,
    localStatus: LocalDeviceStatus,
    recentConnections: List<RecentConnection>,
    connectStatus: ConnectStatus,
    onConnect: (ConnectRequest) -> Unit,
    onInputChange: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val remote: @Composable (Modifier) -> Unit = { cardModifier ->
        RemoteControlCard(recentConnections, connectStatus, onConnect, onInputChange, cardModifier)
    }
    BoxWithConstraints(modifier = modifier) {
        val scroll = Modifier.verticalScroll(rememberScrollState()).padding(24.dp)
        when {
            !canBeControlled -> {
                Column(modifier = scroll) {
                    remote(Modifier.widthIn(max = SinglePaneMaxWidth))
                }
            }

            maxWidth >= TwoPaneWidth -> {
                Row(modifier = scroll, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    LocalDeviceCard(localStatus, Modifier.weight(1f))
                    remote(Modifier.weight(1f))
                }
            }

            else -> {
                Column(modifier = scroll, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LocalDeviceCard(localStatus)
                    remote(Modifier)
                }
            }
        }
    }
}

/** 本机设备码（服务器分配，未知时显示占位）与服务器连接状态；临时密码在 B3 接入。 */
@Composable
private fun LocalDeviceCard(
    status: LocalDeviceStatus,
    modifier: Modifier = Modifier,
) {
    SectionCard(title = stringResource(Res.string.home_local_title), modifier = modifier) {
        LabeledValue(label = stringResource(Res.string.home_local_device_id), value = status.deviceId?.formatted() ?: "--- --- ---")
        LabeledValue(label = stringResource(Res.string.home_local_password), value = "--------")
        val label =
            when (status.connection) {
                ServerConnection.ONLINE -> Res.string.home_status_online
                ServerConnection.CONNECTING -> Res.string.home_status_connecting
                ServerConnection.OFFLINE -> Res.string.home_status_offline
                ServerConnection.NOT_CONFIGURED -> Res.string.home_status_not_configured
                ServerConnection.LAN_ONLY -> Res.string.home_status_lan_only
                ServerConnection.INVALID_ADDRESS -> Res.string.home_status_invalid_server
            }
        AssistChip(onClick = {}, label = { Text(stringResource(label)) })
    }
}

@Composable
private fun LabeledValue(
    label: String,
    value: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace)
    }
}

/** 输入对方设备码；输入满 9 位后按 Luhn 校验位即时提示抄错。点最近连接的条目把设备码填入输入框。 */
@Composable
private fun RemoteControlCard(
    recentConnections: List<RecentConnection>,
    connectStatus: ConnectStatus,
    onConnect: (ConnectRequest) -> Unit,
    onInputChange: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var input by remember { mutableStateOf("") }
    val digits = input.filter { it.isDigit() }
    val parsed = DeviceId.parse(digits)
    val showError = digits.length >= DeviceId.MIN_LENGTH && parsed == null

    SectionCard(title = stringResource(Res.string.home_remote_title), modifier = modifier) {
        OutlinedTextField(
            value = input,
            onValueChange = { value ->
                input = value.filter { it.isDigit() || it == ' ' }.take(DeviceId.MAX_LENGTH + 3)
                onInputChange()
            },
            label = { Text(stringResource(Res.string.home_remote_id_label)) },
            placeholder = { Text("123 456 789") },
            singleLine = true,
            isError = showError,
            supportingText = if (showError) ({ Text(stringResource(Res.string.home_remote_id_invalid)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val enabled = parsed != null && connectStatus != ConnectStatus.Resolving
            Button(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = false)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_control)) }
            OutlinedButton(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = true)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_view)) }
        }
        ConnectStatusText(connectStatus)
        Text(stringResource(Res.string.home_recent_title), style = MaterialTheme.typography.titleSmall)
        RecentConnectionList(recentConnections, onSelect = { input = it.deviceId.formatted() })
    }
}

/** 查找对方时的进度与失败原因（docs/01 §7.2、§7.8）。 */
@Composable
private fun ConnectStatusText(status: ConnectStatus) {
    val (text, isError) =
        when (status) {
            ConnectStatus.Idle -> return
            ConnectStatus.Resolving -> Res.string.home_connect_resolving to false
            ConnectStatus.PeerOffline -> Res.string.home_connect_peer_offline to true
            ConnectStatus.NotConnected -> Res.string.home_connect_not_connected to true
            ConnectStatus.Failed -> Res.string.home_connect_failed to true
        }
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
