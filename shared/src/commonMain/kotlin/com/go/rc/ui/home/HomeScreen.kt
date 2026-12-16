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
import androidx.compose.material3.TextButton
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
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.data.RecentConnection
import com.go.rc.ui.components.RecentConnectionList
import com.go.rc.ui.components.SectionCard
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.home_connect_authenticating
import gorc.shared.generated.resources.home_connect_awaiting_approval
import gorc.shared.generated.resources.home_connect_bad_password
import gorc.shared.generated.resources.home_connect_busy
import gorc.shared.generated.resources.home_connect_cancel
import gorc.shared.generated.resources.home_connect_declined
import gorc.shared.generated.resources.home_connect_failed
import gorc.shared.generated.resources.home_connect_locked_out
import gorc.shared.generated.resources.home_connect_network_failed
import gorc.shared.generated.resources.home_connect_no_response
import gorc.shared.generated.resources.home_connect_not_allowed
import gorc.shared.generated.resources.home_connect_not_connected
import gorc.shared.generated.resources.home_connect_peer_offline
import gorc.shared.generated.resources.home_connect_protocol_unsupported
import gorc.shared.generated.resources.home_connect_remote_hangup
import gorc.shared.generated.resources.home_connect_resolving
import gorc.shared.generated.resources.home_connect_security_violation
import gorc.shared.generated.resources.home_connect_timeout
import gorc.shared.generated.resources.home_connect_unsupported
import gorc.shared.generated.resources.home_local_device_id
import gorc.shared.generated.resources.home_local_password
import gorc.shared.generated.resources.home_local_title
import gorc.shared.generated.resources.home_password_hide
import gorc.shared.generated.resources.home_password_refresh
import gorc.shared.generated.resources.home_password_show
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
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 首页两栏并排显示的最小宽度。 */
private val TwoPaneWidth = 720.dp

/** 只有一栏时的最大宽度，宽屏上不把输入框拉得过长。 */
private val SinglePaneMaxWidth = 560.dp

/**
 * 首页（docs/01-product-design.md §8.1）：左侧“允许控制本机”展示设备码、临时密码与服务器连接状态，右侧输入对方设备码发起连接。
 *
 * 本机不能被控（[canBeControlled] 为 false：Web，以及 V1.0 的鸿蒙，ADR-021）时只显示右侧栏。
 * [onConnect] 由调用方查找对方、输入密码并握手（[connectStatus] 反映进度与失败原因，进行中可 [onCancelConnect]），
 * [onInputChange] 用于清掉上次的失败提示。临时密码默认遮挡，[onRefreshPassword] 立即作废旧密码。
 */
@Composable
internal fun HomeScreen(
    canBeControlled: Boolean,
    localStatus: LocalDeviceStatus,
    temporaryPassword: String?,
    onRefreshPassword: () -> Unit,
    recentConnections: List<RecentConnection>,
    connectStatus: ConnectStatus,
    onConnect: (ConnectRequest) -> Unit,
    onCancelConnect: () -> Unit,
    onInputChange: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val remote: @Composable (Modifier) -> Unit = { cardModifier ->
        RemoteControlCard(recentConnections, connectStatus, onConnect, onCancelConnect, onInputChange, cardModifier)
    }
    val local: @Composable (Modifier) -> Unit = { cardModifier ->
        LocalDeviceCard(localStatus, temporaryPassword, onRefreshPassword, cardModifier)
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
                    local(Modifier.weight(1f))
                    remote(Modifier.weight(1f))
                }
            }

            else -> {
                Column(modifier = scroll, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    local(Modifier)
                    remote(Modifier)
                }
            }
        }
    }
}

/** 本机设备码（服务器分配，未知时显示占位）、临时密码（默认遮挡，可显示、可刷新）与服务器连接状态。 */
@Composable
private fun LocalDeviceCard(
    status: LocalDeviceStatus,
    temporaryPassword: String?,
    onRefreshPassword: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var revealed by remember { mutableStateOf(false) }
    SectionCard(title = stringResource(Res.string.home_local_title), modifier = modifier) {
        LabeledValue(label = stringResource(Res.string.home_local_device_id), value = status.deviceId?.formatted() ?: "--- --- ---")
        val shown =
            when {
                temporaryPassword == null -> "--------"
                revealed -> temporaryPassword
                else -> "•".repeat(temporaryPassword.length)
            }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LabeledValue(label = stringResource(Res.string.home_local_password), value = shown)
            if (temporaryPassword != null) {
                TextButton(onClick = { revealed = !revealed }) {
                    Text(stringResource(if (revealed) Res.string.home_password_hide else Res.string.home_password_show))
                }
                TextButton(onClick = onRefreshPassword) { Text(stringResource(Res.string.home_password_refresh)) }
            }
        }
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
    onCancelConnect: () -> Unit,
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
            val enabled = parsed != null && !connectStatus.inProgress
            Button(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = false)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_control)) }
            OutlinedButton(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = true)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_view)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ConnectStatusText(connectStatus, Modifier.weight(1f, fill = false))
            if (connectStatus.inProgress) {
                TextButton(onClick = onCancelConnect) { Text(stringResource(Res.string.home_connect_cancel)) }
            }
        }
        Text(stringResource(Res.string.home_recent_title), style = MaterialTheme.typography.titleSmall)
        RecentConnectionList(recentConnections, onSelect = { input = it.deviceId.formatted() })
    }
}

/** 连接进度与失败原因（docs/01 §7.2、§7.8）。 */
@Composable
private fun ConnectStatusText(
    status: ConnectStatus,
    modifier: Modifier = Modifier,
) {
    val (text, isError) =
        when (status) {
            ConnectStatus.Idle -> return
            ConnectStatus.Resolving -> stringResource(Res.string.home_connect_resolving) to false
            ConnectStatus.Authenticating -> stringResource(Res.string.home_connect_authenticating) to false
            ConnectStatus.AwaitingApproval -> stringResource(Res.string.home_connect_awaiting_approval) to false
            ConnectStatus.PeerOffline -> stringResource(Res.string.home_connect_peer_offline) to true
            ConnectStatus.NotConnected -> stringResource(Res.string.home_connect_not_connected) to true
            ConnectStatus.Failed -> stringResource(Res.string.home_connect_failed) to true
            ConnectStatus.Unsupported -> stringResource(Res.string.home_connect_unsupported) to true
            is ConnectStatus.Ended -> endedText(status) to true
        }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** 结束原因的文案（docs/01 §7.8）。 */
@Composable
private fun endedText(status: ConnectStatus.Ended): String {
    if (status.reason == CloseReason.REJECTED && status.rejectReason == RejectReason.LOCKED_OUT) {
        val minutes = ((status.retryAfterSeconds ?: SECONDS_PER_MINUTE) + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE
        return stringResource(Res.string.home_connect_locked_out, minutes)
    }
    val text: StringResource =
        when (status.reason) {
            CloseReason.REJECTED -> {
                when (status.rejectReason) {
                    RejectReason.BAD_PASSWORD -> Res.string.home_connect_bad_password
                    RejectReason.USER_DECLINED -> Res.string.home_connect_declined
                    RejectReason.BUSY -> Res.string.home_connect_busy
                    RejectReason.TIMEOUT -> Res.string.home_connect_no_response
                    RejectReason.PROTOCOL_UNSUPPORTED -> Res.string.home_connect_protocol_unsupported
                    RejectReason.NOT_ALLOWED, RejectReason.LOCKED_OUT, null -> Res.string.home_connect_not_allowed
                }
            }

            CloseReason.REMOTE_HANGUP -> {
                Res.string.home_connect_remote_hangup
            }

            CloseReason.PEER_OFFLINE -> {
                Res.string.home_connect_peer_offline
            }

            CloseReason.TIMEOUT -> {
                Res.string.home_connect_timeout
            }

            CloseReason.SECURITY_VIOLATION -> {
                Res.string.home_connect_security_violation
            }

            CloseReason.NETWORK_FAILED -> {
                Res.string.home_connect_network_failed
            }

            CloseReason.LOCAL_HANGUP, CloseReason.PROTOCOL_ERROR -> {
                Res.string.home_connect_failed
            }
        }
    return stringResource(text)
}

private const val SECONDS_PER_MINUTE = 60
