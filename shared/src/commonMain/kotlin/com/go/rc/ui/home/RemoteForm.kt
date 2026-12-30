package com.go.rc.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.go.rc.ConnectPurpose
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.RejectReason
import com.go.rc.core.session.CloseReason
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DISABLED_ALPHA
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LINK_STAGES
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.OnGradientSoft
import com.go.rc.ui.components.PlainField
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.components.card
import com.go.rc.ui.theme.FieldGradient
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_files
import gorc.shared.generated.resources.home_action_more
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.home_action_view_hint
import gorc.shared.generated.resources.home_connect_authenticating
import gorc.shared.generated.resources.home_connect_awaiting_approval
import gorc.shared.generated.resources.home_connect_bad_password
import gorc.shared.generated.resources.home_connect_busy
import gorc.shared.generated.resources.home_connect_cancel
import gorc.shared.generated.resources.home_connect_declined
import gorc.shared.generated.resources.home_connect_failed
import gorc.shared.generated.resources.home_connect_files_unavailable
import gorc.shared.generated.resources.home_connect_insecure_page
import gorc.shared.generated.resources.home_connect_lan_unreachable
import gorc.shared.generated.resources.home_connect_locked_out
import gorc.shared.generated.resources.home_connect_negotiating
import gorc.shared.generated.resources.home_connect_network_failed
import gorc.shared.generated.resources.home_connect_no_direct_path
import gorc.shared.generated.resources.home_connect_no_relay
import gorc.shared.generated.resources.home_connect_no_response
import gorc.shared.generated.resources.home_connect_not_allowed
import gorc.shared.generated.resources.home_connect_not_connected
import gorc.shared.generated.resources.home_connect_peer_not_found
import gorc.shared.generated.resources.home_connect_peer_offline
import gorc.shared.generated.resources.home_connect_protocol_unsupported
import gorc.shared.generated.resources.home_connect_relay_only
import gorc.shared.generated.resources.home_connect_remote_hangup
import gorc.shared.generated.resources.home_connect_resolving
import gorc.shared.generated.resources.home_connect_security_violation
import gorc.shared.generated.resources.home_connect_timeout
import gorc.shared.generated.resources.home_connect_unsupported
import gorc.shared.generated.resources.home_connect_webrtc_disabled
import gorc.shared.generated.resources.home_password_filled
import gorc.shared.generated.resources.home_paste
import gorc.shared.generated.resources.home_paste_empty
import gorc.shared.generated.resources.home_public_mismatch
import gorc.shared.generated.resources.home_public_mismatch_own
import gorc.shared.generated.resources.home_public_use
import gorc.shared.generated.resources.home_remote_ask_input
import gorc.shared.generated.resources.home_remote_id_invalid
import gorc.shared.generated.resources.home_remote_id_label
import gorc.shared.generated.resources.home_remote_peer
import gorc.shared.generated.resources.home_remote_peer_named
import gorc.shared.generated.resources.home_remote_placeholder
import gorc.shared.generated.resources.ic_chevron_down
import gorc.shared.generated.resources.ic_eye
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_pointer
import gorc.shared.generated.resources.ic_warning
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.hypot

/** 输入区压在什么底色上，决定文字与按钮的颜色。 */
internal enum class FormTone { SURFACE, GRADIENT }

/** 连接走到第几个阶段（docs/01 §7.2），没有在连接时为 0。 */
internal val ConnectStatus.stage: Int
    get() =
        when (this) {
            ConnectStatus.Resolving -> 1
            ConnectStatus.Authenticating -> 2
            ConnectStatus.AwaitingApproval -> 3
            ConnectStatus.Negotiating -> LINK_STAGES
            else -> 0
        }

/**
 * 对方卡片。开始建立加密连接（最后一个阶段）时，本机的渐变从连线的一端漫过来：[revealFromTop] 为 true 时从上边中点
 * （窄屏），否则从左边的连线处（宽屏）。[content] 按当前底色换文字与按钮的颜色。
 */
@Composable
internal fun PeerCard(
    status: ConnectStatus,
    gradient: HeroGradient,
    revealFromTop: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (FormTone) -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    val negotiating = status == ConnectStatus.Negotiating
    val revealed by animateFloatAsState(if (negotiating) 1f else 0f, tween(durationMillis = if (negotiating) REVEAL_MILLIS else 160))
    Box(modifier = modifier.card(shape)) {
        if (revealed > 0f) {
            Box(Modifier.matchParentSize().clip(CircleReveal(revealed, revealFromTop)).heroGradient(gradient, shape))
        }
        // 渐变盖过大半之后文字与按钮才换成渐变上的颜色，否则一开始会是白底白字。
        content(if (revealed > 0.5f) FormTone.GRADIENT else FormTone.SURFACE)
    }
}

/** 从边缘一点向外扩大的圆：[progress] 为 1 时盖满整块区域。 */
private class CircleReveal(
    private val progress: Float,
    private val fromTop: Boolean,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val center =
            if (fromTop) {
                Offset(size.width / 2, 0f)
            } else {
                Offset(0f, with(density) { (HeroTopPadding + HeroLabelHeight + HeroMainHeight / 2).toPx() })
            }
        val radius = hypot(size.width, size.height) * progress
        return Outline.Generic(Path().apply { addOval(Rect(center, radius)) })
    }
}

/** 宽屏卡片的标题：“对方”，认得出是哪台设备时带上名称。 */
@Composable
internal fun PeerLabel(
    peerName: String?,
    tone: FormTone,
    modifier: Modifier = Modifier,
) {
    val color by animateColorAsState(if (tone == FormTone.GRADIENT) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
    Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        Text(
            if (peerName ==
                null
            ) {
                stringResource(Res.string.home_remote_peer)
            } else {
                stringResource(Res.string.home_remote_peer_named, peerName)
            },
            color = color,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 输入对方设备码或局域网地址；纯数字输满 9 位后按 Luhn 校验位即时提示抄错。“粘贴”（或直接把复制的连接信息粘贴进输入框）
 * 一次填好对方与临时密码。连接进行中主按钮变为“取消”。没有连线的版面（[showProgress]）在输入框下显示进度。
 */
@Composable
internal fun RemoteForm(
    draft: RemoteDraft,
    clipboard: ClipboardAccess?,
    status: ConnectStatus,
    hint: StringResource?,
    tone: FormTone,
    actions: HomeActions,
    large: Boolean,
    showProgress: Boolean,
    canTransfer: Boolean,
    /** 粘贴的连接信息写明了对方用的公共服务器，而本机碰不上它（ADR-040）。 */
    mismatch: PublicMismatch? = null,
) {
    var pasteEmpty by remember { mutableStateOf(false) }
    var askInput by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val target = draft.target()
    val digitsOnly = draft.text.all { it.isDigit() || it == ' ' }
    val invalid = digitsOnly && draft.trusted == null && draft.text.count { it.isDigit() } >= DeviceId.MIN_LENGTH && target == null
    val onGradient = tone == FormTone.GRADIENT
    val busy = status.inProgress
    val connect: (ConnectPurpose) -> Unit = { purpose ->
        if (target != null) {
            actions.onConnect(ConnectRequest(target, purpose, password = draft.password))
        } else {
            // 按钮不置灰：第一次打开时输入框是空的，灰着的主按钮看不出下一步该做什么。
            askInput = true
            focus.requestFocus()
        }
    }

    PlainField(
        value = draft.text,
        onValueChange = { value ->
            pasteEmpty = false
            askInput = false
            // 整段连接信息被粘贴进来（多行或带标签）时按连接信息填；否则只是在输入设备码或地址。
            val pasted = if (value.length > draft.text.length + 1) RemoteDraft.fromText(value) else null
            actions.onDraftChange(
                pasted ?: RemoteDraft(text = value.filter { it.isLetterOrDigit() || it in ALLOWED_SYMBOLS }.take(MAX_INPUT_LENGTH)),
            )
        },
        label = stringResource(Res.string.home_remote_id_label),
        placeholder = stringResource(Res.string.home_remote_placeholder),
        enabled = !busy,
        height = if (large) HeroMainHeight else 56.dp,
        // 压在渐变上时描边会糊成一片，靠底色区分。
        border = if (onGradient) null else FieldGradient,
        background = MaterialTheme.colorScheme.surface,
        textStyle =
            MaterialTheme.typography.bodyLarge.copy(
                fontFamily = if (draft.text.all { it.code < 0x80 }) GoRcTheme.numbers else MaterialTheme.typography.bodyLarge.fontFamily,
                // 带端口的局域网地址比设备码长一倍，缩小一档才放得下。
                fontSize =
                    when {
                        draft.text.length > LONG_INPUT_LENGTH -> 18.sp
                        large -> 24.sp
                        else -> 21.sp
                    },
                fontWeight = FontWeight.Medium,
            ),
        placeholderStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = if (large) 18.sp else 16.sp),
        contentPadding = PaddingValues(start = 17.dp, end = 8.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        trailing =
            if (clipboard != null && clipboard.canRead) {
                {
                    TextAction(
                        stringResource(Res.string.home_paste),
                        enabled = !busy,
                        onClick = {
                            val pasted = clipboard.readText()?.let(RemoteDraft::fromText)
                            pasteEmpty = pasted == null
                            if (pasted != null) actions.onDraftChange(pasted)
                        },
                    )
                }
            } else {
                null
            },
    )
    val progress = progressText(status)
    val error = if (invalid) stringResource(Res.string.home_remote_id_invalid) else errorText(status)
    when {
        progress != null -> if (showProgress) StageLine(progress, status.stage, onGradient)
        error != null -> ErrorLine(error, onGradient)
        askInput && target == null -> FormHint(stringResource(Res.string.home_remote_ask_input), onGradient)
        pasteEmpty -> FormHint(stringResource(Res.string.home_paste_empty), onGradient)
        draft.password != null -> FormHint(stringResource(Res.string.home_password_filled), onGradient)
        hint != null -> FormHint(stringResource(hint), onGradient)
    }
    if (mismatch != null && !busy) MismatchNotice(mismatch, onGradient)
    FormButtons(busy, onGradient, large, canTransfer, connect, actions.onCancelConnect)
}

/**
 * 连接前就选要做什么（ADR-042）：远程控制、传输文件；“仅查看”用得少，收进旁边的箭头里。窄屏放不下一行，主按钮单独占一行。
 * 本机不能收发文件时（浏览器）没有“传输文件”，“仅查看”直接摆出来。
 */
@Composable
private fun FormButtons(
    busy: Boolean,
    onGradient: Boolean,
    large: Boolean,
    canTransfer: Boolean,
    connect: (ConnectPurpose) -> Unit,
    onCancel: () -> Unit,
) {
    val height = if (large) 50.dp else 46.dp
    val soft = if (onGradient) ButtonTone.ON_GRADIENT_SOFT else ButtonTone.SOFT
    val main: @Composable (Modifier) -> Unit = { modifier ->
        AppButton(
            text = stringResource(if (busy) Res.string.home_connect_cancel else Res.string.home_action_control),
            onClick = { if (busy) onCancel() else connect(ConnectPurpose.CONTROL) },
            tone = if (onGradient) ButtonTone.ON_GRADIENT else ButtonTone.ACCENT,
            icon = if (busy) null else Res.drawable.ic_pointer,
            height = height,
            modifier = modifier,
        )
    }
    val files: @Composable (Modifier) -> Unit = { modifier ->
        AppButton(
            text = stringResource(Res.string.home_action_files),
            onClick = { connect(ConnectPurpose.FILES) },
            enabled = !busy,
            tone = soft,
            icon = Res.drawable.ic_folder,
            height = height,
            modifier = modifier,
        )
    }
    val gap = Arrangement.spacedBy(10.dp)
    Column(modifier = Modifier.padding(top = if (large) 16.dp else 11.dp), verticalArrangement = gap) {
        when {
            !canTransfer -> {
                Row(horizontalArrangement = gap) {
                    main(Modifier.weight(1f))
                    AppButton(
                        text = stringResource(Res.string.home_action_view),
                        onClick = { connect(ConnectPurpose.VIEW) },
                        enabled = !busy,
                        tone = soft,
                        height = height,
                    )
                }
            }

            large -> {
                Row(horizontalArrangement = gap) {
                    main(Modifier.weight(1f))
                    files(Modifier.weight(1f))
                    MoreAction(busy, onGradient, height) { connect(ConnectPurpose.VIEW) }
                }
            }

            else -> {
                main(Modifier.fillMaxWidth())
                Row(horizontalArrangement = gap) {
                    files(Modifier.weight(1f))
                    MoreAction(busy, onGradient, height) { connect(ConnectPurpose.VIEW) }
                }
            }
        }
    }
}

/** 箭头按钮和它的菜单，现在只有“仅查看”。 */
@Composable
private fun MoreAction(
    busy: Boolean,
    onGradient: Boolean,
    height: Dp,
    onView: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(Res.string.home_action_more)
    val scheme = MaterialTheme.colorScheme
    Box {
        Box(
            modifier =
                Modifier
                    .size(height)
                    .alpha(if (busy) DISABLED_ALPHA else 1f)
                    .clip(RoundedCornerShape(height * 0.34f))
                    .background(if (onGradient) OnGradientSoft else scheme.surfaceVariant)
                    .clickable(enabled = !busy, role = Role.DropdownList) { open = true }
                    .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            LineIcon(
                Res.drawable.ic_chevron_down,
                contentDescription = null,
                size = 18.dp,
                tint = if (onGradient) Color.White else scheme.onSurface,
            )
        }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp), containerColor = scheme.surface) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(Res.string.home_action_view), style = MaterialTheme.typography.bodyLarge)
                        HintText(stringResource(Res.string.home_action_view_hint))
                    }
                },
                leadingIcon = { LineIcon(Res.drawable.ic_eye, contentDescription = null, size = 18.dp, tint = scheme.onSurfaceVariant) },
                onClick = {
                    open = false
                    onView()
                },
            )
        }
    }
}

@Composable
private fun FormHint(
    text: String,
    onGradient: Boolean,
) {
    HintText(
        text,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
        color = if (onGradient) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 对方用的公共服务器（[name]）本机没有选。[onUse] 为一键选上；本机用着自己的服务器时为 null，只说明。 */
internal class PublicMismatch(
    val name: String,
    val onUse: (() -> Unit)?,
)

/** 不拦着连接：两台设备在同一局域网里时照样连得上。选不选由用户点，不替用户做主。 */
@Composable
private fun MismatchNotice(
    mismatch: PublicMismatch,
    onGradient: Boolean,
) {
    val text = if (mismatch.onUse != null) Res.string.home_public_mismatch else Res.string.home_public_mismatch_own
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.weight(1f)) { FormHint(stringResource(text, mismatch.name), onGradient) }
        if (mismatch.onUse != null) {
            TextAction(
                stringResource(Res.string.home_public_use),
                onClick = mismatch.onUse,
                color = if (onGradient) Color.White else MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** 失败原因。渐变上的红字看不清，改用白字，靠图标区分。读屏软件会主动念出来。 */
@Composable
private fun ErrorLine(
    text: String,
    onGradient: Boolean,
) {
    val color = if (onGradient) Color.White else MaterialTheme.colorScheme.error
    Row(
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 9.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        LineIcon(Res.drawable.ic_warning, contentDescription = null, size = 17.dp, tint = color)
        HintText(text, color = color)
    }
}

/** 没有连线时的进度：四个点加当前阶段的说明。 */
@Composable
private fun StageLine(
    text: String,
    stage: Int,
    onGradient: Boolean,
) {
    val color = if (onGradient) Color.White else MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier.padding(start = 4.dp, top = 11.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(LINK_STAGES) { index ->
            Box(Modifier.size(7.dp).background(color.copy(alpha = if (index < stage) 1f else 0.3f), CircleShape))
        }
        HintText(text, Modifier.padding(start = 4.dp), color = if (onGradient) Color.White else MaterialTheme.colorScheme.onSurface)
    }
}

/** 连接进度的文案（docs/01 §7.2）；没有在连接时为 null。 */
@Composable
internal fun progressText(status: ConnectStatus): String? =
    when (status) {
        ConnectStatus.Resolving -> stringResource(Res.string.home_connect_resolving)
        ConnectStatus.Authenticating -> stringResource(Res.string.home_connect_authenticating)
        ConnectStatus.AwaitingApproval -> stringResource(Res.string.home_connect_awaiting_approval)
        ConnectStatus.Negotiating -> stringResource(Res.string.home_connect_negotiating)
        else -> null
    }

/** 失败原因的文案（docs/01 §7.8）；没有失败时为 null。 */
@Composable
internal fun errorText(status: ConnectStatus): String? =
    when (status) {
        ConnectStatus.PeerOffline -> stringResource(Res.string.home_connect_peer_offline)

        ConnectStatus.FilesUnavailable -> stringResource(Res.string.home_connect_files_unavailable)

        ConnectStatus.PeerNotFound -> stringResource(Res.string.home_connect_peer_not_found)

        ConnectStatus.NoDirectPath -> stringResource(Res.string.home_connect_no_direct_path)

        ConnectStatus.NotConnected -> stringResource(Res.string.home_connect_not_connected)

        ConnectStatus.LanUnreachable -> stringResource(Res.string.home_connect_lan_unreachable)

        ConnectStatus.RelayOnly -> stringResource(Res.string.home_connect_relay_only)

        ConnectStatus.NoRelay -> stringResource(Res.string.home_connect_no_relay)

        ConnectStatus.Failed -> stringResource(Res.string.home_connect_failed)

        ConnectStatus.Unsupported -> stringResource(Res.string.home_connect_unsupported)

        ConnectStatus.WebRtcDisabled -> stringResource(Res.string.home_connect_webrtc_disabled)

        ConnectStatus.InsecurePage -> stringResource(Res.string.home_connect_insecure_page)

        is ConnectStatus.Ended -> endedText(status)

        ConnectStatus.Idle, ConnectStatus.Resolving, ConnectStatus.Authenticating, ConnectStatus.AwaitingApproval,
        ConnectStatus.Negotiating,
        -> null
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

/** 超过这个长度的输入用小一档的字号（设备码连空格 11 个字符，不带端口的地址最多 15 个）。 */
private const val LONG_INPUT_LENGTH = 15

/** 渐变漫过对方卡片的时长。这段时间媒体连接正在建立，不会为了动画多等（见 App 的 HANDOFF_MILLIS）。 */
private const val REVEAL_MILLIS = 480
