package com.go.rc.ui.controlled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.go.rc.PendingApproval
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.ui.components.label
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.approval_accept_countdown
import gorc.shared.generated.resources.approval_decline
import gorc.shared.generated.resources.approval_safety_number
import gorc.shared.generated.resources.approval_subtitle
import gorc.shared.generated.resources.approval_subtitle_lan
import gorc.shared.generated.resources.approval_title
import gorc.shared.generated.resources.approval_trust
import gorc.shared.generated.resources.approval_trust_hint
import gorc.shared.generated.resources.approval_warning
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** 确认窗口的倒计时（秒）：与握手的确认时限（HandshakeTimeouts.approvalMillis）一致，到时由握手取消并关闭窗口。 */
private const val APPROVAL_SECONDS = 30

/** 防诈提醒期间“接受”按钮延迟可点的秒数（docs/01 §8.4）。 */
private const val ACCEPT_DELAY_SECONDS = 3

/**
 * 被控端连接确认窗口（docs/01 §8.4 的简化版）：对方名称、平台、设备码、安全码、可逐项取消的权限、防诈提醒、拒绝 / 接受（倒计时）。
 *
 * 还不区分“该设备第一次连接”，防诈提醒与 3 秒延迟每次都显示。点窗口外不会关闭，必须明确选择或等待超时。
 *
 * 还没有信任过的设备可以勾选“信任此设备”（docs/03 §6.4），默认不勾。“被控时需要我确认”关闭时不会出现这个窗口（docs/03 §8）。
 */
@Composable
internal fun ApprovalDialog(pending: PendingApproval) {
    val request = pending.request
    var selected by remember(pending) { mutableStateOf(request.requested) }
    var trustDevice by remember(pending) { mutableStateOf(false) }
    var elapsed by remember(pending) { mutableIntStateOf(0) }
    LaunchedEffect(pending) {
        while (elapsed < APPROVAL_SECONDS) {
            delay(1_000)
            elapsed += 1
        }
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(Res.string.approval_title, request.peerName)) },
        text = {
            // 手机横屏时放不下全部内容，要能滚动到最后的提醒。
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // 经服务器时显示服务器认证的设备码；局域网直连时对方声称的设备码未经认证，改显示它的 IP（docs/03 §10）。
                val platform = stringResource(request.peerPlatform.label)
                Text(
                    when (val peer = request.peer) {
                        is PeerAddress.Relay -> stringResource(Res.string.approval_subtitle, platform, peer.deviceId.formatted())
                        is PeerAddress.Lan -> stringResource(Res.string.approval_subtitle_lan, platform, peer.host)
                    },
                )
                Text(
                    stringResource(Res.string.approval_safety_number, request.safetyNumber),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                )
                request.requested.sortedBy { it.ordinal }.forEach { permission ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = permission in selected,
                            // 查看屏幕是任何会话的必选权限，不能取消。
                            enabled = permission != SessionPermission.VIEW_SCREEN,
                            onCheckedChange = { checked -> selected = if (checked) selected + permission else selected - permission },
                        )
                        Text(stringResource(permission.label))
                    }
                }
                if (request.canTrust) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = trustDevice, onCheckedChange = { trustDevice = it })
                        Column {
                            Text(stringResource(Res.string.approval_trust))
                            Text(
                                stringResource(Res.string.approval_trust_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Text(
                    stringResource(Res.string.approval_warning),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(onClick = { pending.accept(selected, trustDevice) }, enabled = elapsed >= ACCEPT_DELAY_SECONDS) {
                Text(stringResource(Res.string.approval_accept_countdown, (APPROVAL_SECONDS - elapsed).coerceAtLeast(0)))
            }
        },
        dismissButton = {
            TextButton(onClick = { pending.decline() }) { Text(stringResource(Res.string.approval_decline)) }
        },
    )
}
