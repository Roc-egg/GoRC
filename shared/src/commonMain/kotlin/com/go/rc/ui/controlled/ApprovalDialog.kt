package com.go.rc.ui.controlled

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.go.rc.PendingApproval
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.model.filesOnly
import com.go.rc.core.session.handshake.PeerAddress
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.GradientSwitch
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.SafetyDigits
import com.go.rc.ui.components.icon
import com.go.rc.ui.components.label
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.approval_accept_countdown
import gorc.shared.generated.resources.approval_audio_hint
import gorc.shared.generated.resources.approval_decline
import gorc.shared.generated.resources.approval_files_allowed
import gorc.shared.generated.resources.approval_files_denied
import gorc.shared.generated.resources.approval_subtitle
import gorc.shared.generated.resources.approval_subtitle_lan
import gorc.shared.generated.resources.approval_this_device
import gorc.shared.generated.resources.approval_title
import gorc.shared.generated.resources.approval_title_files
import gorc.shared.generated.resources.approval_trust
import gorc.shared.generated.resources.approval_trust_hint
import gorc.shared.generated.resources.approval_warning
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_clipboard
import gorc.shared.generated.resources.ic_close
import gorc.shared.generated.resources.ic_eye
import gorc.shared.generated.resources.ic_file
import gorc.shared.generated.resources.ic_pointer
import gorc.shared.generated.resources.ic_power
import gorc.shared.generated.resources.ic_shield
import gorc.shared.generated.resources.ic_sound
import gorc.shared.generated.resources.ic_warning
import gorc.shared.generated.resources.safety_number_label
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.stringResource

/** 确认窗口的倒计时（秒）：与握手的确认时限（HandshakeTimeouts.approvalMillis）一致，到时由握手取消并关闭窗口。 */
private const val APPROVAL_SECONDS = 30

/** 防诈提醒期间“接受”按钮延迟可点的秒数（docs/01 §8.4）。 */
private const val ACCEPT_DELAY_SECONDS = 3

/**
 * 被控端连接确认窗口（docs/01 §8.4）：对方名称、平台、设备码、安全码、可逐项取消的权限、防诈提醒、拒绝 / 接受（倒计时）。
 * 抬头是同一条连线停在半路：对方到盾牌是实线，盾牌到本机是虚线，等用户点头；盾牌外圈随倒计时缩短。
 *
 * 还不区分“该设备第一次连接”，防诈提醒与 3 秒延迟每次都显示。点窗口外不会关闭，必须明确选择或等待超时。
 *
 * 还没有信任过的设备可以勾选“信任此设备”（docs/03 §6.4），默认不勾。“被控时需要我确认”关闭时不会出现这个窗口（docs/03 §8）。
 */
@Composable
internal fun ApprovalDialog(
    pending: PendingApproval,
    localPlatform: DevicePlatform,
) {
    val request = pending.request
    // 只传文件（ADR-042）：没有可以勾选的，写明能做什么、不能做什么。
    val filesOnly = request.requested.filesOnly
    var selected by remember(pending) { mutableStateOf(request.requested) }
    var trustDevice by remember(pending) { mutableStateOf(false) }
    var elapsed by remember(pending) { mutableIntStateOf(0) }
    LaunchedEffect(pending) {
        while (elapsed < APPROVAL_SECONDS) {
            delay(1_000)
            elapsed += 1
        }
    }
    AppDialog(onDismiss = null, maxWidth = 476.dp) { dialogWidth, dialogHeight ->
        val remaining = (APPROVAL_SECONDS - elapsed).coerceAtLeast(0)
        // 手机横屏时高度很小，去掉抬头，把地方留给安全码、权限与提醒。
        if (dialogHeight >=
            460.dp
        ) {
            ApprovalHeader(request.peerName, request.peerPlatform, localPlatform, remaining / APPROVAL_SECONDS.toFloat())
        }
        // 手机横屏时放不下全部内容，要能滚动到最后的提醒；按钮不随内容滚走。
        Column(
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 22.dp, end = 22.dp, top = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    stringResource(if (filesOnly) Res.string.approval_title_files else Res.string.approval_title, request.peerName),
                    style = MaterialTheme.typography.titleMedium,
                )
                // 经服务器时显示服务器认证的设备码；局域网直连时对方声称的设备码未经认证，改显示它的 IP（docs/03 §10）。
                val platform = stringResource(request.peerPlatform.label)
                Text(
                    when (val peer = request.peer) {
                        is PeerAddress.Relay -> stringResource(Res.string.approval_subtitle, platform, peer.deviceId.formatted())
                        is PeerAddress.Lan -> stringResource(Res.string.approval_subtitle_lan, platform, peer.host)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HintText(stringResource(Res.string.safety_number_label), Modifier.padding(top = 2.dp))
                SafetyDigits(request.safetyNumber, groupsPerRow = if (dialogWidth >= 400.dp) 6 else 3)
            }
            if (filesOnly) {
                FilesScope()
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PermissionChips(request.requested, selected) { selected = it }
                    if (SessionPermission.AUDIO in selected) HintText(stringResource(Res.string.approval_audio_hint))
                }
            }
            if (request.canTrust) {
                val title = stringResource(Res.string.approval_trust)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.bodyLarge)
                        HintText(stringResource(Res.string.approval_trust_hint))
                    }
                    GradientSwitch(trustDevice, { trustDevice = it }, label = title)
                }
            }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val color = MaterialTheme.colorScheme.onErrorContainer
                LineIcon(Res.drawable.ic_warning, contentDescription = null, size = 19.dp, tint = color)
                Text(stringResource(Res.string.approval_warning), color = color, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(modifier = Modifier.padding(22.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppButton(
                stringResource(Res.string.approval_decline),
                onClick = { pending.decline() },
                tone = ButtonTone.SOFT,
                height = 48.dp,
                modifier = Modifier.weight(1f),
            )
            AppButton(
                stringResource(Res.string.approval_accept_countdown, remaining),
                onClick = { pending.accept(selected, trustDevice) },
                enabled = elapsed >= ACCEPT_DELAY_SECONDS,
                height = 48.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** [remaining] 为剩余时间的比例，1 → 0。 */
@Composable
private fun ApprovalHeader(
    peerName: String,
    peerPlatform: DevicePlatform,
    localPlatform: DevicePlatform,
    remaining: Float,
) {
    val ring by animateFloatAsState(remaining, tween(durationMillis = 1_000, easing = LinearEasing))
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heroGradient(HeroGradient.CARD, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .padding(horizontal = 14.dp, vertical = 16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        HeaderDevice(peerPlatform.icon, peerName)
        Box(modifier = Modifier.weight(1f).height(52.dp), contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxWidth().height(52.dp)) {
                val middle = size.height / 2
                val center = Offset(size.width / 2, middle)
                val shield = 23.dp.toPx()
                val stroke = 3.dp.toPx()
                drawLine(Color.White, Offset(0f, middle), Offset(center.x - shield - 5.dp.toPx(), middle), stroke, StrokeCap.Round)
                drawLine(
                    Color.White.copy(alpha = 0.85f),
                    Offset(center.x + shield + 5.dp.toPx(), middle),
                    Offset(size.width, middle),
                    stroke,
                    StrokeCap.Round,
                    PathEffect.dashPathEffect(floatArrayOf(0.1f, 8.dp.toPx())),
                )
                drawCircle(Color.White.copy(alpha = 0.2f), shield, center)
                drawArc(
                    color = Color.White,
                    startAngle = -90f,
                    sweepAngle = 360f * ring,
                    useCenter = false,
                    topLeft = center - Offset(shield, shield),
                    size = Size(shield * 2, shield * 2),
                    style = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            LineIcon(Res.drawable.ic_shield, contentDescription = null, size = 24.dp, tint = Color.White)
        }
        HeaderDevice(localPlatform.icon, stringResource(Res.string.approval_this_device))
    }
}

@Composable
private fun HeaderDevice(
    icon: DrawableResource,
    name: String,
) {
    Column(
        modifier = Modifier.width(104.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(modifier = Modifier.size(52.dp).background(Color.White, RoundedCornerShape(17.dp)), contentAlignment = Alignment.Center) {
            LineIcon(icon, contentDescription = null, size = 26.dp, tint = GoRcColors.DawnBlue)
        }
        Text(
            name,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun FilesScope() {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(
                    scheme.surfaceVariant,
                    RoundedCornerShape(16.dp),
                ).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(true to Res.string.approval_files_allowed, false to Res.string.approval_files_denied).forEach { (allowed, text) ->
            val color = if (allowed) scheme.onSurface else scheme.onSurfaceVariant
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                LineIcon(
                    if (allowed) Res.drawable.ic_check else Res.drawable.ic_close,
                    contentDescription = null,
                    size = 17.dp,
                    tint = if (allowed) scheme.primary else color,
                )
                Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = color)
            }
        }
    }
}

/** 申请的权限，点一下取消或恢复。查看屏幕是任何会话的必选权限，不能取消。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionChips(
    requested: Set<SessionPermission>,
    selected: Set<SessionPermission>,
    onChange: (Set<SessionPermission>) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        requested.sortedBy { it.ordinal }.forEach { permission ->
            val on = permission in selected
            val scheme = MaterialTheme.colorScheme
            Row(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(if (on) scheme.primaryContainer else scheme.surfaceVariant)
                        .toggleable(
                            value = on,
                            enabled = permission != SessionPermission.VIEW_SCREEN,
                            role = Role.Checkbox,
                            onValueChange = { onChange(if (it) selected + permission else selected - permission) },
                        ).defaultMinSize(minHeight = 38.dp)
                        .padding(start = 12.dp, end = 15.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LineIcon(
                    // 授予与否不能只靠颜色区分：授予的打勾，取消的换回该权限自己的图标。
                    if (on) Res.drawable.ic_check else permission.icon,
                    contentDescription = null,
                    size = 17.dp,
                    tint = if (on) scheme.primary else scheme.onSurfaceVariant,
                )
                Text(
                    stringResource(permission.label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (on) scheme.onSurface else scheme.onSurfaceVariant,
                )
            }
        }
    }
}

private val SessionPermission.icon: DrawableResource
    get() =
        when (this) {
            SessionPermission.VIEW_SCREEN -> Res.drawable.ic_eye
            SessionPermission.CONTROL_INPUT -> Res.drawable.ic_pointer
            SessionPermission.CLIPBOARD -> Res.drawable.ic_clipboard
            SessionPermission.FILE_TRANSFER -> Res.drawable.ic_file
            SessionPermission.AUDIO -> Res.drawable.ic_sound
            SessionPermission.SYSTEM_ACTIONS -> Res.drawable.ic_power
        }
