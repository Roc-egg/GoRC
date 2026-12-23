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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.go.rc.AppEnvironment
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.ConnectTarget
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.model.DeviceId
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.signal.LanAddress
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.ConnectionShareText
import com.go.rc.data.RecentConnection
import com.go.rc.data.TrustedHost
import com.go.rc.ui.components.LanDeviceList
import com.go.rc.ui.components.RecentConnectionList
import com.go.rc.ui.components.SectionCard
import com.go.rc.ui.components.TrustedHostList
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.devices_lan_title
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.home_connect_authenticating
import gorc.shared.generated.resources.home_connect_awaiting_approval
import gorc.shared.generated.resources.home_connect_bad_password
import gorc.shared.generated.resources.home_connect_busy
import gorc.shared.generated.resources.home_connect_cancel
import gorc.shared.generated.resources.home_connect_declined
import gorc.shared.generated.resources.home_connect_failed
import gorc.shared.generated.resources.home_connect_insecure_page
import gorc.shared.generated.resources.home_connect_lan_unreachable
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
import gorc.shared.generated.resources.home_connect_webrtc_disabled
import gorc.shared.generated.resources.home_copied
import gorc.shared.generated.resources.home_copy_connection
import gorc.shared.generated.resources.home_input_enable
import gorc.shared.generated.resources.home_input_explain
import gorc.shared.generated.resources.home_input_off
import gorc.shared.generated.resources.home_local_device_id
import gorc.shared.generated.resources.home_local_lan_address
import gorc.shared.generated.resources.home_local_password
import gorc.shared.generated.resources.home_local_title
import gorc.shared.generated.resources.home_password_filled
import gorc.shared.generated.resources.home_password_hide
import gorc.shared.generated.resources.home_password_refresh
import gorc.shared.generated.resources.home_password_show
import gorc.shared.generated.resources.home_paste
import gorc.shared.generated.resources.home_paste_empty
import gorc.shared.generated.resources.home_recent_title
import gorc.shared.generated.resources.home_remote_id_invalid
import gorc.shared.generated.resources.home_remote_id_label
import gorc.shared.generated.resources.home_remote_placeholder
import gorc.shared.generated.resources.home_remote_title
import gorc.shared.generated.resources.home_status_connecting
import gorc.shared.generated.resources.home_status_invalid_server
import gorc.shared.generated.resources.home_status_lan_only
import gorc.shared.generated.resources.home_status_not_configured
import gorc.shared.generated.resources.home_status_offline
import gorc.shared.generated.resources.home_status_online
import gorc.shared.generated.resources.home_web_hint_lan
import gorc.shared.generated.resources.home_web_hint_server
import gorc.shared.generated.resources.share_device_id
import gorc.shared.generated.resources.share_lan_address
import gorc.shared.generated.resources.share_password
import gorc.shared.generated.resources.share_title
import gorc.shared.generated.resources.trusted_hosts_title
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 首页两栏并排显示的最小宽度。 */
private val TwoPaneWidth = 720.dp

/**
 * 首页输入框下的连接提示；null 为不提示。只有浏览器需要：它不能发现局域网设备，不说明的话首页只剩一个空输入框，
 * 看不出该填什么。https 页面连不了局域网地址（[AppEnvironment.securePage]），这时只能先配置信令服务器；已经配置了就不再提示。
 * 不在安全上下文里的网页根本不能连接，由 [ConnectStatus.InsecurePage] 说明，这里不再建议填地址。
 */
internal fun connectHint(
    environment: AppEnvironment,
    connection: ServerConnection,
): StringResource? =
    when {
        environment.platform != DevicePlatform.WEB || !environment.secureContext -> null
        !environment.securePage -> Res.string.home_web_hint_lan
        connection == ServerConnection.NOT_CONFIGURED || connection == ServerConnection.LAN_ONLY -> Res.string.home_web_hint_server
        else -> null
    }

/** 只有一栏时的最大宽度，宽屏上不把输入框拉得过长。 */
private val SinglePaneMaxWidth = 560.dp

/**
 * 首页“远程控制设备”输入框的内容（由 App 持有，设备页选中局域网设备时也会填进来）。
 * [lanDevice]、[lanHint]、[password] 只在输入框文字没被改动时有效：用户一改就清掉，免得把密码用在别的设备上。
 */
internal data class RemoteDraft(
    val text: String = "",
    /** 从发现列表选中的设备（输入框里是它的地址）。 */
    val lanDevice: LanDevice? = null,
    /** 粘贴的连接信息里同时有设备码与局域网地址时的地址：先试局域网，连不上再经服务器。 */
    val lanHint: LanAddress? = null,
    /** 粘贴的临时密码；有它时连接不再询问密码。 */
    val password: String? = null,
) {
    /** 输入框内容对应的连接目标；既不是有效设备码也不是局域网地址时为 null。 */
    fun target(): ConnectTarget? {
        lanDevice?.let { device ->
            if (text ==
                device.address.toString()
            ) {
                return ConnectTarget.Lan(device.address, device.name, device.fingerprint)
            }
        }
        if (text.all { it.isDigit() || it == ' ' }) {
            return DeviceId.parse(text.filter { it.isDigit() })?.let { ConnectTarget.Device(it, lanHint) }
        }
        return LanAddress.parse(text)?.let { ConnectTarget.Lan(it) }
    }

    companion object {
        fun forDevice(device: LanDevice): RemoteDraft = RemoteDraft(text = device.address.toString(), lanDevice = device)

        /** 从一段文字（粘贴的连接信息，或只是设备码、地址）得到输入框内容；什么都认不出时返回 null。 */
        fun fromText(text: String): RemoteDraft? {
            ConnectionShareText.parse(text)?.let { share ->
                val deviceId = share.deviceId
                return if (deviceId != null) {
                    RemoteDraft(text = deviceId.formatted(), lanHint = share.lanAddress, password = share.password)
                } else {
                    RemoteDraft(text = share.lanAddress.toString(), password = share.password)
                }
            }
            val trimmed = text.trim()
            if (trimmed.all { it.isDigit() || it == ' ' }) {
                DeviceId
                    .parse(
                        trimmed.filter { it.isDigit() },
                    )?.let { return RemoteDraft(it.formatted()) }
            }
            return LanAddress.parse(trimmed)?.let { RemoteDraft(it.toString()) }
        }
    }
}

/**
 * 首页（docs/01-product-design.md §8.1）：左侧“允许控制本机”展示设备码、局域网地址、临时密码与服务器连接状态，
 * 可一键复制连接信息；右侧输入（或粘贴）对方设备码、局域网地址发起连接，并列出局域网里发现的设备（docs/01 §7.5）。
 *
 * 本机不能被控（[canBeControlled] 为 false：Web、V1.0 的鸿蒙（ADR-021），以及 B9 之前的 Android 与 iOS）时只显示右侧栏。
 * [onConnect] 由调用方查找对方、输入密码并握手（[connectStatus] 反映进度与失败原因，进行中可 [onCancelConnect]）。
 * 临时密码默认遮挡，[onRefreshPassword] 立即作废旧密码。[clipboard] 为 null 的平台不显示复制、粘贴按钮，只能写的
 * （鸿蒙）不显示粘贴按钮。[hint] 为输入框下的说明（[connectHint]）。
 * [onEnableInput] 不为 null 表示对方现在只能查看、还不能操控本机（Android 没有开启无障碍服务），显示说明与“去开启”。
 */
@Composable
internal fun HomeScreen(
    canBeControlled: Boolean,
    localStatus: LocalDeviceStatus,
    temporaryPassword: String?,
    onRefreshPassword: () -> Unit,
    clipboard: ClipboardAccess?,
    draft: RemoteDraft,
    onDraftChange: (RemoteDraft) -> Unit,
    lanDevices: List<LanDevice>,
    trustedHosts: List<TrustedHost>,
    recentConnections: List<RecentConnection>,
    connectStatus: ConnectStatus,
    onConnect: (ConnectRequest) -> Unit,
    onCancelConnect: () -> Unit,
    modifier: Modifier = Modifier,
    hint: StringResource? = null,
    onEnableInput: (() -> Unit)? = null,
) {
    val remote: @Composable (Modifier) -> Unit = { cardModifier ->
        RemoteControlCard(
            draft,
            onDraftChange,
            clipboard,
            lanDevices,
            trustedHosts,
            recentConnections,
            connectStatus,
            onConnect,
            onCancelConnect,
            hint,
            cardModifier,
        )
    }
    val local: @Composable (Modifier) -> Unit = { cardModifier ->
        LocalDeviceCard(localStatus, temporaryPassword, onRefreshPassword, clipboard, onEnableInput, cardModifier)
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

/**
 * 本机设备码（服务器分配，未知时显示占位；仅局域网模式不显示）、局域网地址、临时密码（默认遮挡，可显示、可刷新）、
 * “复制连接信息”与服务器连接状态。
 */
@Composable
private fun LocalDeviceCard(
    status: LocalDeviceStatus,
    temporaryPassword: String?,
    onRefreshPassword: () -> Unit,
    clipboard: ClipboardAccess?,
    onEnableInput: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var revealed by remember { mutableStateOf(false) }
    SectionCard(title = stringResource(Res.string.home_local_title), modifier = modifier) {
        if (status.connection != ServerConnection.LAN_ONLY) {
            LabeledValue(label = stringResource(Res.string.home_local_device_id), value = status.deviceId?.formatted() ?: "--- --- ---")
        }
        status.lanAddress?.let { LabeledValue(label = stringResource(Res.string.home_local_lan_address), value = it.toString()) }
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
        if (clipboard != null && temporaryPassword != null && (status.deviceId != null || status.lanAddress != null)) {
            CopyConnectionButton(status, temporaryPassword, clipboard)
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
        if (onEnableInput != null) InputDisabledNotice(onEnableInput)
    }
}

/** 先说明服务做什么、不做什么，再由用户自己去系统设置里开启（docs/01 §7.1）。 */
@Composable
private fun InputDisabledNotice(onEnable: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(Res.string.home_input_off), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(Res.string.home_input_explain),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = onEnable) { Text(stringResource(Res.string.home_input_enable)) }
    }
}

/** 把设备码、局域网地址与临时密码按 docs/01 §8.1 的格式复制到剪贴板，按钮文字短暂变为“已复制”。 */
@Composable
private fun CopyConnectionButton(
    status: LocalDeviceStatus,
    temporaryPassword: String,
    clipboard: ClipboardAccess,
) {
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_FEEDBACK_MILLIS)
            copied = false
        }
    }
    val title = stringResource(Res.string.share_title)
    val deviceIdLine =
        status.deviceId
            ?.takeIf {
                status.connection != ServerConnection.LAN_ONLY
            }?.let { stringResource(Res.string.share_device_id, it.formatted()) }
    val addressLine = status.lanAddress?.let { stringResource(Res.string.share_lan_address, it.toString()) }
    val passwordLine = stringResource(Res.string.share_password, temporaryPassword)
    OutlinedButton(onClick = {
        clipboard.writeText(ConnectionShareText.format(title, deviceIdLine, addressLine, passwordLine))
        copied = true
    }) {
        Text(stringResource(if (copied) Res.string.home_copied else Res.string.home_copy_connection))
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

/**
 * 输入对方设备码或局域网地址；纯数字输满 9 位后按 Luhn 校验位即时提示抄错。“粘贴”（或直接把复制的连接信息粘贴进输入框）
 * 一次填好对方与临时密码。点局域网设备或最近连接的条目把它填入输入框；信任了本机的设备不用填，点按钮直接连接。
 */
@Composable
private fun RemoteControlCard(
    draft: RemoteDraft,
    onDraftChange: (RemoteDraft) -> Unit,
    clipboard: ClipboardAccess?,
    lanDevices: List<LanDevice>,
    trustedHosts: List<TrustedHost>,
    recentConnections: List<RecentConnection>,
    connectStatus: ConnectStatus,
    onConnect: (ConnectRequest) -> Unit,
    onCancelConnect: () -> Unit,
    hint: StringResource?,
    modifier: Modifier = Modifier,
) {
    var pasteEmpty by remember { mutableStateOf(false) }
    val target = draft.target()
    val digitsOnly = draft.text.all { it.isDigit() || it == ' ' }
    val showError = digitsOnly && draft.text.count { it.isDigit() } >= DeviceId.MIN_LENGTH && target == null

    SectionCard(title = stringResource(Res.string.home_remote_title), modifier = modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft.text,
                onValueChange = { value ->
                    pasteEmpty = false
                    // 整段连接信息被粘贴进来（多行或带标签）时按连接信息填；否则只是在输入设备码或地址。
                    val pasted = if (value.length > draft.text.length + 1) RemoteDraft.fromText(value) else null
                    onDraftChange(
                        pasted ?: RemoteDraft(text = value.filter { it.isLetterOrDigit() || it in ALLOWED_SYMBOLS }.take(MAX_INPUT_LENGTH)),
                    )
                },
                label = { Text(stringResource(Res.string.home_remote_id_label)) },
                placeholder = { Text(stringResource(Res.string.home_remote_placeholder)) },
                singleLine = true,
                isError = showError,
                supportingText =
                    when {
                        showError -> ({ Text(stringResource(Res.string.home_remote_id_invalid)) })
                        pasteEmpty -> ({ Text(stringResource(Res.string.home_paste_empty)) })
                        draft.password != null -> ({ Text(stringResource(Res.string.home_password_filled)) })
                        hint != null -> ({ Text(stringResource(hint)) })
                        else -> null
                    },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
            if (clipboard != null && clipboard.canRead) {
                TextButton(onClick = {
                    val pasted = clipboard.readText()?.let(RemoteDraft::fromText)
                    pasteEmpty = pasted == null
                    if (pasted != null) onDraftChange(pasted)
                }) { Text(stringResource(Res.string.home_paste)) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val enabled = target != null && !connectStatus.inProgress
            Button(
                onClick = { target?.let { onConnect(ConnectRequest(it, viewOnly = false, password = draft.password)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_control)) }
            OutlinedButton(
                onClick = { target?.let { onConnect(ConnectRequest(it, viewOnly = true, password = draft.password)) } },
                enabled = enabled,
            ) { Text(stringResource(Res.string.home_action_view)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ConnectStatusText(connectStatus, Modifier.weight(1f, fill = false))
            if (connectStatus.inProgress) {
                TextButton(onClick = onCancelConnect) { Text(stringResource(Res.string.home_connect_cancel)) }
            }
        }
        if (trustedHosts.isNotEmpty()) {
            Text(stringResource(Res.string.trusted_hosts_title), style = MaterialTheme.typography.titleSmall)
            TrustedHostList(
                trustedHosts,
                lanDevices,
                enabled = !connectStatus.inProgress,
                onConnect = { host, viewOnly -> onConnect(ConnectRequest(ConnectTarget.Trusted(host), viewOnly)) },
            )
        }
        if (lanDevices.isNotEmpty()) {
            Text(stringResource(Res.string.devices_lan_title), style = MaterialTheme.typography.titleSmall)
            LanDeviceList(lanDevices, onSelect = { onDraftChange(RemoteDraft.forDevice(it)) })
        }
        Text(stringResource(Res.string.home_recent_title), style = MaterialTheme.typography.titleSmall)
        RecentConnectionList(recentConnections, onSelect = { onDraftChange(RemoteDraft(it.deviceId.formatted())) })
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
            ConnectStatus.LanUnreachable -> stringResource(Res.string.home_connect_lan_unreachable) to true
            ConnectStatus.Failed -> stringResource(Res.string.home_connect_failed) to true
            ConnectStatus.Unsupported -> stringResource(Res.string.home_connect_unsupported) to true
            ConnectStatus.WebRtcDisabled -> stringResource(Res.string.home_connect_webrtc_disabled) to true
            ConnectStatus.InsecurePage -> stringResource(Res.string.home_connect_insecure_page) to true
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

                    // 免密连接被拒（NOT_TRUSTED）时 App 会改问密码，走不到这里。
                    RejectReason.NOT_ALLOWED, RejectReason.LOCKED_OUT, RejectReason.NOT_TRUSTED, null -> Res.string.home_connect_not_allowed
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

/** 输入框里除字母数字外允许的字符：设备码分组的空格、IP 地址的点与端口的冒号、主机名的连字符。 */
private const val ALLOWED_SYMBOLS = " .:-"
private const val MAX_INPUT_LENGTH = 64
private const val COPIED_FEEDBACK_MILLIS = 2_000L
