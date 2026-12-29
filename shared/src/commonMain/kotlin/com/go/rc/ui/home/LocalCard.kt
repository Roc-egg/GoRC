package com.go.rc.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.core.signal.PublicServers
import com.go.rc.data.ConnectionShareText
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_copied
import gorc.shared.generated.resources.home_copy_connection
import gorc.shared.generated.resources.home_local_lan_address
import gorc.shared.generated.resources.home_local_name
import gorc.shared.generated.resources.home_local_name_view_only
import gorc.shared.generated.resources.home_local_password
import gorc.shared.generated.resources.home_password_hide
import gorc.shared.generated.resources.home_password_refresh
import gorc.shared.generated.resources.home_password_show
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_copy
import gorc.shared.generated.resources.ic_eye
import gorc.shared.generated.resources.ic_eye_off
import gorc.shared.generated.resources.ic_refresh
import gorc.shared.generated.resources.share_device_id
import gorc.shared.generated.resources.share_lan_address
import gorc.shared.generated.resources.share_password
import gorc.shared.generated.resources.share_public_servers
import gorc.shared.generated.resources.share_title
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * 本机卡片（docs/01 §8.1）：设备码（服务器分配，未知时显示占位）、临时密码（默认遮挡，可显示、可刷新）与局域网地址，
 * 一键复制连接信息。“仅局域网”模式没有设备码，大字改为显示局域网地址。[width] 用来选大字的字号，保证一行放得下。
 */
@Composable
internal fun LocalCard(
    name: String,
    acceptsInput: Boolean,
    status: LocalDeviceStatus,
    temporaryPassword: String?,
    onRefreshPassword: () -> Unit,
    clipboard: ClipboardAccess?,
    wide: Boolean,
    width: Dp,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(24.dp)
    val lanOnly = status.connection == ServerConnection.LAN_ONLY
    val address = status.lanAddress?.toString()
    val main = if (lanOnly) address ?: "—" else status.deviceId?.formatted() ?: "--- --- ---"
    // 小屏手机（宽 320dp）上密码与地址并排放不下，都收紧一点。
    val narrow = width < 330.dp
    // 滚动容器会切掉顶边以外的投影，窄屏卡片离顶边近，投影小一些才看不出切口。
    val glow = if (wide) 14.dp else 6.dp
    Column(
        modifier =
            modifier
                .shadow(glow, shape, ambientColor = GoRcColors.DawnBlue, spotColor = GoRcColors.DawnBlue)
                .heroGradient(if (wide && width >= SplitGradientWidth) HeroGradient.LOCAL else HeroGradient.CARD, shape)
                .padding(horizontal = if (wide) 26.dp else 18.dp, vertical = if (wide) HeroTopPadding else 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(HeroLabelHeight),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(if (acceptsInput) Res.string.home_local_name else Res.string.home_local_name_view_only, name),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (clipboard != null && temporaryPassword != null && (status.deviceId != null || address != null)) {
                CopyConnectionButton(status, temporaryPassword, clipboard)
            }
        }
        Box(modifier = Modifier.height(if (wide) HeroMainHeight else 56.dp), contentAlignment = Alignment.CenterStart) {
            NumberText(main, size = mainTextSize(main, width - if (wide) 52.dp else 36.dp), weight = FontWeight.Medium, color = Color.White)
        }
        Row(
            modifier = Modifier.padding(top = if (wide) 18.dp else 4.dp),
            horizontalArrangement =
                Arrangement.spacedBy(
                    if (wide) {
                        24.dp
                    } else if (narrow) {
                        8.dp
                    } else {
                        18.dp
                    },
                ),
        ) {
            PasswordValue(temporaryPassword, onRefreshPassword, narrow)
            if (!lanOnly && address != null) {
                CardValue(stringResource(Res.string.home_local_lan_address)) {
                    NumberText(address, size = if (narrow) 14 else 16, weight = FontWeight.Medium, color = Color.White)
                }
            }
        }
    }
}

/** 大字的字号：在 [available] 宽度里一行放得下，最大 46。数字等宽，每个约 0.62 个字号宽，空格与标点窄一半。 */
private fun mainTextSize(
    text: String,
    available: Dp,
): Int {
    val units = text.sumOf { if (it.isDigit() || it == '-') 0.62 else 0.3 }
    return (available.value / units).toInt().coerceIn(20, 46)
}

@Composable
private fun CardValue(
    label: String,
    content: @Composable () -> Unit,
) {
    Column {
        Text(label, color = Color.White, style = MaterialTheme.typography.bodySmall)
        Row(modifier = Modifier.height(34.dp), verticalAlignment = Alignment.CenterVertically) { content() }
    }
}

@Composable
private fun PasswordValue(
    password: String?,
    onRefresh: () -> Unit,
    narrow: Boolean,
) {
    var revealed by remember { mutableStateOf(false) }
    CardValue(stringResource(Res.string.home_local_password)) {
        val shown =
            when {
                password == null -> "--------"
                revealed -> password
                else -> "•".repeat(password.length)
            }
        // 遮挡与显示时宽度不同，留出固定宽度，后面的按钮才不会跳动。
        NumberText(
            shown,
            size = if (narrow) 14 else 16,
            weight = FontWeight.Medium,
            color = Color.White,
            modifier = Modifier.widthIn(min = if (narrow) 70.dp else 80.dp),
        )
        if (password != null) {
            IconAction(
                if (revealed) Res.drawable.ic_eye_off else Res.drawable.ic_eye,
                stringResource(if (revealed) Res.string.home_password_hide else Res.string.home_password_show),
                onClick = { revealed = !revealed },
                size = 34.dp,
                tint = Color.White,
            )
            IconAction(
                Res.drawable.ic_refresh,
                stringResource(Res.string.home_password_refresh),
                onClick = onRefresh,
                size = 34.dp,
                tint = Color.White,
            )
        }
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
            ?.takeIf { status.connection != ServerConnection.LAN_ONLY }
            ?.let { stringResource(Res.string.share_device_id, it.formatted()) }
    val addressLine = status.lanAddress?.let { stringResource(Res.string.share_lan_address, it.toString()) }
    val passwordLine = stringResource(Res.string.share_password, temporaryPassword)
    val publicNames = PublicServers.meeting(status.publicServers).joinToString(" / ") { it.name }
    val publicLine = if (publicNames.isEmpty()) null else stringResource(Res.string.share_public_servers, publicNames)
    AppButton(
        text = stringResource(if (copied) Res.string.home_copied else Res.string.home_copy_connection),
        onClick = {
            clipboard.writeText(ConnectionShareText.format(title, deviceIdLine, addressLine, passwordLine, publicLine))
            copied = true
        },
        tone = ButtonTone.ON_GRADIENT,
        height = 32.dp,
        icon = if (copied) Res.drawable.ic_check else Res.drawable.ic_copy,
    )
}

private const val COPIED_FEEDBACK_MILLIS = 2_000L
