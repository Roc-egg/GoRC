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
import com.go.rc.core.model.DeviceId
import com.go.rc.data.RecentConnection
import com.go.rc.ui.components.RecentConnectionList
import com.go.rc.ui.components.SectionCard
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.home_local_device_id
import gorc.shared.generated.resources.home_local_password
import gorc.shared.generated.resources.home_local_title
import gorc.shared.generated.resources.home_recent_title
import gorc.shared.generated.resources.home_remote_id_invalid
import gorc.shared.generated.resources.home_remote_id_label
import gorc.shared.generated.resources.home_remote_title
import gorc.shared.generated.resources.home_status_offline
import org.jetbrains.compose.resources.stringResource

/** 首页两栏并排显示的最小宽度。 */
private val TwoPaneWidth = 720.dp

/** 只有一栏时的最大宽度，宽屏上不把输入框拉得过长。 */
private val SinglePaneMaxWidth = 560.dp

/**
 * 首页（docs/01-product-design.md §8.1）：左侧“允许控制本机”展示设备码与临时密码，右侧输入对方设备码发起连接。
 *
 * 本机不能被控（[canBeControlled] 为 false：Web，以及 V1.0 的鸿蒙，ADR-021）时只显示右侧栏。
 */
@Composable
fun HomeScreen(
    canBeControlled: Boolean,
    recentConnections: List<RecentConnection>,
    onConnect: (ConnectRequest) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier) {
        val scroll = Modifier.verticalScroll(rememberScrollState()).padding(24.dp)
        when {
            !canBeControlled -> {
                Column(modifier = scroll) {
                    RemoteControlCard(recentConnections, onConnect, Modifier.widthIn(max = SinglePaneMaxWidth))
                }
            }

            maxWidth >= TwoPaneWidth -> {
                Row(modifier = scroll, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    LocalDeviceCard(Modifier.weight(1f))
                    RemoteControlCard(recentConnections, onConnect, Modifier.weight(1f))
                }
            }

            else -> {
                Column(modifier = scroll, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LocalDeviceCard()
                    RemoteControlCard(recentConnections, onConnect)
                }
            }
        }
    }
}

/** 本机设备码与临时密码；接入信令服务（批次 B2）前显示占位符。 */
@Composable
private fun LocalDeviceCard(modifier: Modifier = Modifier) {
    SectionCard(title = stringResource(Res.string.home_local_title), modifier = modifier) {
        LabeledValue(label = stringResource(Res.string.home_local_device_id), value = "--- --- ---")
        LabeledValue(label = stringResource(Res.string.home_local_password), value = "--------")
        AssistChip(onClick = {}, label = { Text(stringResource(Res.string.home_status_offline)) })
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
    onConnect: (ConnectRequest) -> Unit,
    modifier: Modifier = Modifier,
) {
    var input by remember { mutableStateOf("") }
    val digits = input.filter { it.isDigit() }
    val parsed = DeviceId.parse(digits)
    val showError = digits.length >= DeviceId.MIN_LENGTH && parsed == null

    SectionCard(title = stringResource(Res.string.home_remote_title), modifier = modifier) {
        OutlinedTextField(
            value = input,
            onValueChange = { value -> input = value.filter { it.isDigit() || it == ' ' }.take(DeviceId.MAX_LENGTH + 3) },
            label = { Text(stringResource(Res.string.home_remote_id_label)) },
            placeholder = { Text("123 456 789") },
            singleLine = true,
            isError = showError,
            supportingText = if (showError) ({ Text(stringResource(Res.string.home_remote_id_invalid)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = false)) } },
                enabled = parsed != null,
            ) { Text(stringResource(Res.string.home_action_control)) }
            OutlinedButton(
                onClick = { parsed?.let { onConnect(ConnectRequest(it.formatted(), viewOnly = true)) } },
                enabled = parsed != null,
            ) { Text(stringResource(Res.string.home_action_view)) }
        }
        Text(stringResource(Res.string.home_recent_title), style = MaterialTheme.typography.titleSmall)
        RecentConnectionList(recentConnections, onSelect = { input = it.deviceId.formatted() })
    }
}
