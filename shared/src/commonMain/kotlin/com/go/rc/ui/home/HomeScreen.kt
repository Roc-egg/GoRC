package com.go.rc.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.go.rc.AppEnvironment
import com.go.rc.ConnectPurpose
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.LocalDeviceStatus
import com.go.rc.ServerConnection
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.session.link.ClipboardAccess
import com.go.rc.data.TrustedController
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DeviceText
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.LinkEnd
import com.go.rc.ui.components.LinkLine
import com.go.rc.ui.components.NoDevicesText
import com.go.rc.ui.components.PathLabel
import com.go.rc.ui.components.PathMark
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.components.card
import com.go.rc.ui.components.label
import com.go.rc.ui.devices.DeviceEntry
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.theme.HeroGap
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.approval_trust
import gorc.shared.generated.resources.device_not_controllable
import gorc.shared.generated.resources.home_action_files
import gorc.shared.generated.resources.home_devices_all
import gorc.shared.generated.resources.home_devices_title
import gorc.shared.generated.resources.home_input_enable
import gorc.shared.generated.resources.home_input_explain
import gorc.shared.generated.resources.home_input_off
import gorc.shared.generated.resources.home_local_name
import gorc.shared.generated.resources.home_password_paused
import gorc.shared.generated.resources.home_remote_intro
import gorc.shared.generated.resources.home_remote_title
import gorc.shared.generated.resources.home_sharing_on
import gorc.shared.generated.resources.home_sharing_on_hint
import gorc.shared.generated.resources.home_sharing_stop
import gorc.shared.generated.resources.home_trust_offer_dismiss
import gorc.shared.generated.resources.home_trust_offer_hint
import gorc.shared.generated.resources.home_trust_offer_title
import gorc.shared.generated.resources.home_web_hint_lan
import gorc.shared.generated.resources.home_web_hint_server
import gorc.shared.generated.resources.ic_chevron_right
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_warning
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** 两张卡片左右并排的最小宽度。 */
private val SplitWidth = 740.dp

/** 设备列表排成三列的最小宽度。 */
private val ThreeColumnWidth = 900.dp

/** 内容的最大宽度，宽屏上不把卡片拉得过长。 */
private val MaxContentWidth = 1180.dp

/**
 * 左右两张卡片拼成一片渐变的最小卡片宽度。再窄的话，亮部会压到本机的局域网地址与对方的名称上，白字看不清，
 * 两张都改用亮部在右上角的铺法。
 */
internal val SplitGradientWidth = 476.dp

private val HeroShape = RoundedCornerShape(24.dp)

/**
 * 输入框下的连接提示；null 为不提示。只有浏览器需要：它不能发现局域网设备，不说明的话首页只剩一个空输入框，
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

/** 首页的事件回调。 */
internal class HomeActions(
    val onDraftChange: (RemoteDraft) -> Unit,
    val onConnect: (ConnectRequest) -> Unit,
    val onCancelConnect: () -> Unit,
    val onRefreshPassword: () -> Unit,
    /** 在列表里选中一台设备：填好并直接发起连接。 */
    val onOpenDevice: (DeviceEntry, ConnectPurpose) -> Unit,
    val onShowAllDevices: () -> Unit,
)

/**
 * 首页（docs/01-product-design.md §8.1）：“本机”与“对方”是一条线的两端。本机是一张渐变卡片，显示设备码、局域网地址与临时密码；
 * 对方卡片里输入（或粘贴）设备码、局域网地址发起连接，连接的四个阶段沿两张卡片之间的线走过去，开始建立加密连接时
 * 同一片渐变漫到对方卡片上。下面是常用设备，点一下直接连接。
 *
 * 本机不能被控（[canBeControlled] 为 false：Web、V1.0 的鸿蒙（ADR-021）、iOS）时没有本机卡片，渐变直接用在输入区。
 * [clipboard] 为 null 的平台不显示复制、粘贴按钮，只能写的（鸿蒙、Web）不显示粘贴按钮。[hint] 为输入框下的说明（[connectHint]）。
 * [trustOffer] 不为 null 时询问要不要信任刚控制过本机的设备（ADR-029）。
 * [onEnableInput] 不为 null 表示对方现在只能查看、还不能操控本机（Android 没有开启无障碍服务），显示说明与“去开启”。
 */
@Composable
internal fun HomeScreen(
    canBeControlled: Boolean,
    localName: String,
    localStatus: LocalDeviceStatus,
    temporaryPassword: String?,
    clipboard: ClipboardAccess?,
    draft: RemoteDraft,
    peerName: String?,
    devices: List<DeviceEntry>,
    discoversLan: Boolean,
    connectStatus: ConnectStatus,
    actions: HomeActions,
    modifier: Modifier = Modifier,
    /** 本机能收发文件（浏览器不能）：可以不控制、只传文件（ADR-042）。 */
    canTransfer: Boolean = false,
    hint: StringResource? = null,
    onEnableInput: (() -> Unit)? = null,
    trustOffer: TrustedController? = null,
    onTrust: (TrustedController) -> Unit = {},
    onDismissTrust: () -> Unit = {},
    /** 本机被控时是否接受操作；false（鸿蒙，ADR-031）时本机卡片写明别人只能看画面。 */
    acceptsInput: Boolean = true,
    /** 不为 null 表示广播扩展正在共享（iOS 27 以下，ADR-032）：说明情况并提供停止。 */
    onStopSharing: (() -> Unit)? = null,
    mismatch: PublicMismatch? = null,
    /** 密码输错太多次，用密码连接还要暂停几分钟（docs/03 §7）；0 为没有暂停。 */
    passwordPausedMinutes: Int = 0,
) {
    BoxWithConstraints(modifier = modifier.verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= SplitWidth
        val gutter = if (wide) 24.dp else 14.dp
        val contentWidth = minOf(maxWidth, MaxContentWidth) - gutter * 2
        Column(
            modifier =
                Modifier
                    .widthIn(max = MaxContentWidth)
                    .fillMaxWidth()
                    .padding(horizontal = gutter)
                    .padding(top = 6.dp, bottom = 24.dp),
        ) {
            val local: @Composable (Modifier) -> Unit = { cardModifier ->
                LocalCard(
                    name = localName,
                    acceptsInput = acceptsInput,
                    status = localStatus,
                    temporaryPassword = temporaryPassword,
                    onRefreshPassword = actions.onRefreshPassword,
                    clipboard = clipboard,
                    wide = wide,
                    width = if (wide) (contentWidth - HeroGap) / 2 else contentWidth,
                    modifier = cardModifier,
                )
            }
            val form: @Composable (FormTone) -> Unit = { tone ->
                // 有本机卡片时进度显示在连线旁边，否则显示在输入框下。
                RemoteForm(
                    draft,
                    clipboard,
                    connectStatus,
                    hint,
                    tone,
                    actions,
                    large = wide,
                    showProgress = !canBeControlled,
                    canTransfer = canTransfer,
                    mismatch = mismatch,
                )
            }
            when {
                canBeControlled && wide -> {
                    val joined = (contentWidth - HeroGap) / 2 >= SplitGradientWidth
                    SplitHero(connectStatus, peerName, if (joined) HeroGradient.PEER else HeroGradient.CARD, local, form)
                }

                canBeControlled -> {
                    StackedHero(connectStatus, local, form)
                }

                wide -> {
                    BannerHero(hint == null, form)
                }

                else -> {
                    CompactHero(localName, form)
                }
            }
            if (passwordPausedMinutes > 0) PasswordPausedNotice(passwordPausedMinutes)
            if (trustOffer != null) TrustOfferNotice(trustOffer, wide, onTrust, onDismissTrust)
            if (onStopSharing != null) ScreenSharingNotice(onStopSharing)
            if (onEnableInput != null) InputDisabledNotice(onEnableInput)
            DeviceSection(devices, contentWidth, wide, discoversLan, connectStatus.inProgress, canTransfer, actions)
        }
    }
}

/** 宽屏：两张等高的卡片，中间一条线。线与设备码、输入框的中线对齐。 */
@Composable
private fun SplitHero(
    status: ConnectStatus,
    peerName: String?,
    peerGradient: HeroGradient,
    local: @Composable (Modifier) -> Unit,
    form: @Composable (FormTone) -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            local(Modifier.weight(1f).fillMaxHeight())
            Spacer(Modifier.width(HeroGap))
            PeerCard(status, peerGradient, revealFromTop = false, Modifier.weight(1f).fillMaxHeight()) { tone ->
                Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = HeroTopPadding)) {
                    PeerLabel(peerName, tone, Modifier.height(HeroLabelHeight))
                    form(tone)
                }
            }
        }
        LinkLine(
            stage = status.stage,
            vertical = false,
            modifier = Modifier.align(Alignment.TopCenter).offset(y = HeroLineY - LinkEnd).size(HeroGap + LinkEnd * 2, LinkEnd * 2),
        )
        progressText(status)?.let { text ->
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.TopCenter).offset(y = HeroLineY + 16.dp).width(HeroGap - 4.dp),
            )
        }
    }
}

/** 窄屏：上下两张卡片，竖向的短线连着，进度文字在线的右边。 */
@Composable
private fun StackedHero(
    status: ConnectStatus,
    local: @Composable (Modifier) -> Unit,
    form: @Composable (FormTone) -> Unit,
) {
    local(Modifier.fillMaxWidth())
    // 线的两端要压在卡片边缘上，所以画在两张卡片之上，并且比间隔高出两个半径。
    Row(modifier = Modifier.fillMaxWidth().height(StackedGap).zIndex(1f), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        LinkLine(status.stage, vertical = true, Modifier.requiredHeight(StackedGap + LinkEnd * 2).width(LinkEnd * 2))
        Box(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
            progressText(status)?.let { HintText(it, color = MaterialTheme.colorScheme.onBackground) }
        }
    }
    PeerCard(status, HeroGradient.BANNER, revealFromTop = true, Modifier.fillMaxWidth()) { tone ->
        Column(modifier = Modifier.padding(14.dp)) { form(tone) }
    }
}

/** 只作主控端、宽屏（浏览器、iPad、鸿蒙平板）：横贯页面的渐变，说明在左，输入区在右。 */
@Composable
private fun BannerHero(
    showIntro: Boolean,
    form: @Composable (FormTone) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heroGradient(HeroGradient.BANNER, RoundedCornerShape(28.dp))
                .padding(start = 40.dp, end = 32.dp, top = 40.dp, bottom = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(Res.string.home_remote_title),
                color = Color.White,
                fontSize = 27.sp,
                lineHeight = 36.sp,
                fontWeight = FontWeight.SemiBold,
            )
            // 浏览器的提示写在输入框下面，已经说明了填什么，不再重复。
            if (showIntro) {
                Text(stringResource(Res.string.home_remote_intro), color = Color.White, style = MaterialTheme.typography.bodyLarge)
            }
        }
        Column(
            modifier =
                Modifier
                    .weight(1.15f)
                    .widthIn(max = 480.dp)
                    .card(HeroShape)
                    .padding(20.dp),
        ) { form(FormTone.SURFACE) }
    }
}

/** 只作主控端、窄屏（iOS、鸿蒙手机）：输入区直接放在渐变卡片上。 */
@Composable
private fun CompactHero(
    localName: String,
    form: @Composable (FormTone) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heroGradient(HeroGradient.CARD, HeroShape)
                .padding(horizontal = 18.dp, vertical = 20.dp),
    ) {
        Text(stringResource(Res.string.home_remote_title), color = Color.White, style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(Res.string.home_local_name, localName),
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 2.dp, bottom = 16.dp),
        )
        form(FormTone.GRADIENT)
    }
}

/** 有人在猜密码，或自己输错了太多次：说明为什么现在用密码连不上。 */
@Composable
private fun PasswordPausedNotice(minutes: Int) {
    Row(
        modifier =
            Modifier
                .padding(top = 14.dp)
                .fillMaxWidth()
                .card(RoundedCornerShape(20.dp))
                .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(Res.drawable.ic_warning),
            contentDescription = null,
            tint = GoRcTheme.palette.relay,
            modifier = Modifier.size(22.dp),
        )
        Text(stringResource(Res.string.home_password_paused, minutes), style = MaterialTheme.typography.bodyMedium)
    }
}

/** 没有经过确认窗口（关闭了“被控时需要我确认”，或用固定密码连接）就没有机会勾选信任，会话结束后在这里问一次（ADR-029）。 */
@Composable
private fun TrustOfferNotice(
    controller: TrustedController,
    wide: Boolean,
    onTrust: (TrustedController) -> Unit,
    onDismiss: () -> Unit,
) {
    val text: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
            DeviceTile(controller.platform, controller.publicKey, lit = true, size = 40.dp)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(Res.string.home_trust_offer_title, controller.name), style = MaterialTheme.typography.titleSmall)
                HintText(stringResource(Res.string.home_trust_offer_hint))
            }
        }
    }
    val actions: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppButton(stringResource(Res.string.home_trust_offer_dismiss), onDismiss, tone = ButtonTone.SOFT, height = 40.dp)
            AppButton(stringResource(Res.string.approval_trust), { onTrust(controller) }, height = 40.dp)
        }
    }
    val card =
        Modifier
            .padding(top = 14.dp)
            .fillMaxWidth()
            .card(RoundedCornerShape(20.dp))
            .padding(16.dp)
    if (wide) {
        Row(modifier = card, horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            text(Modifier.weight(1f))
            actions()
        }
    } else {
        Column(modifier = card, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            text(Modifier.fillMaxWidth())
            actions()
        }
    }
}

/** 先说明服务做什么、不做什么，再由用户自己去系统设置里开启（docs/01 §7.1）。 */
@Composable
private fun InputDisabledNotice(onEnable: () -> Unit) {
    Row(
        modifier =
            Modifier
                .padding(top = 14.dp)
                .fillMaxWidth()
                .card(RoundedCornerShape(20.dp))
                .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.home_input_off), style = MaterialTheme.typography.titleSmall)
            HintText(stringResource(Res.string.home_input_explain))
        }
        AppButton(stringResource(Res.string.home_input_enable), onEnable, tone = ButtonTone.SOFT, height = 40.dp)
    }
}

/** 广播扩展接手后，主应用这一页说明切到别的应用也不会断，并提供停止。 */
@Composable
private fun ScreenSharingNotice(onStop: () -> Unit) {
    Row(
        modifier =
            Modifier
                .padding(top = 14.dp)
                .fillMaxWidth()
                .card(RoundedCornerShape(20.dp))
                .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.home_sharing_on), style = MaterialTheme.typography.titleSmall)
            HintText(stringResource(Res.string.home_sharing_on_hint))
        }
        AppButton(stringResource(Res.string.home_sharing_stop), onStop, tone = ButtonTone.SOFT, height = 40.dp)
    }
}

/** 常用设备：最多列 [HOME_DEVICES] 台，其余到“设备”页看。 */
@Composable
private fun DeviceSection(
    devices: List<DeviceEntry>,
    width: Dp,
    wide: Boolean,
    discoversLan: Boolean,
    busy: Boolean,
    canTransfer: Boolean,
    actions: HomeActions,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 14.dp, bottom = 4.dp).height(36.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(Res.string.home_devices_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        if (devices.size > HOME_DEVICES) {
            TextAction(stringResource(Res.string.home_devices_all, devices.size), actions.onShowAllDevices)
        }
    }
    val shown = devices.take(HOME_DEVICES)
    when {
        shown.isEmpty() -> {
            Box(modifier = Modifier.fillMaxWidth().card(RoundedCornerShape(20.dp)).padding(horizontal = 18.dp, vertical = 22.dp)) {
                NoDevicesText(discoversLan)
            }
        }

        wide -> {
            val columns = if (width >= ThreeColumnWidth - 48.dp) 3 else 2
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                shown.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach {
                            DeviceCard(
                                it,
                                enabled = !busy && it.controllable,
                                onClick = { actions.onOpenDevice(it, ConnectPurpose.CONTROL) },
                                onFiles = if (canTransfer) ({ actions.onOpenDevice(it, ConnectPurpose.FILES) }) else null,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }

        else -> {
            Column(modifier = Modifier.fillMaxWidth().card(RoundedCornerShape(22.dp)).clip(RoundedCornerShape(22.dp))) {
                shown.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    DeviceLine(
                        entry,
                        onClick = { actions.onOpenDevice(entry, ConnectPurpose.CONTROL) },
                        onFiles = if (canTransfer) ({ actions.onOpenDevice(entry, ConnectPurpose.FILES) }) else null,
                        enabled = !busy && entry.controllable,
                    )
                }
            }
        }
    }
}

/** 宽屏的设备卡片，点一下就连接；鼠标移上去时右侧换成文件夹按钮（[onFiles]，只传文件），没有的平台换成“前进”。 */
@Composable
private fun DeviceCard(
    entry: DeviceEntry,
    enabled: Boolean,
    onClick: () -> Unit,
    onFiles: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    Row(
        modifier =
            modifier
                .card(shape)
                .clip(shape)
                .hoverable(interactions, enabled)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 15.dp)
                .height(76.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(entry.platform, entry.key, lit = entry.nearby && entry.controllable)
        DeviceText(entry, Modifier.weight(1f))
        if (hovered && onFiles != null) {
            FilesAction(onFiles)
        } else if (hovered) {
            Box(
                modifier = Modifier.size(34.dp).clip(RoundedCornerShape(17.dp)).drawBehind { drawRect(AccentGradient) },
                contentAlignment = Alignment.Center,
            ) { LineIcon(Res.drawable.ic_chevron_right, contentDescription = null, size = 18.dp, tint = Color.White) }
        } else {
            entry.path?.let { path ->
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PathMark(path)
                    HintText(stringResource(path.label))
                }
            }
            if (!entry.controllable) HintText(stringResource(Res.string.device_not_controllable))
        }
    }
}

@Composable
private fun FilesAction(onClick: () -> Unit) {
    IconAction(
        Res.drawable.ic_folder,
        stringResource(Res.string.home_action_files),
        onClick,
        size = 36.dp,
        tint = MaterialTheme.colorScheme.primary,
        selected = true,
    )
}

/** 窄屏列表里的一行。触屏没有“移上去”，文件夹按钮（[onFiles]）一直在。 */
@Composable
internal fun DeviceLine(
    entry: DeviceEntry,
    onClick: () -> Unit,
    onFiles: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(PaddingValues(horizontal = 14.dp, vertical = 10.dp)),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(entry.platform, entry.key, lit = entry.nearby && entry.controllable, size = 40.dp)
        DeviceText(entry, Modifier.weight(1f))
        // 多了文件夹按钮就放不下文字，下面的说明会被截断；在不在局域网里说明中已经写了。
        entry.path?.let { if (onFiles != null) PathMark(it) else PathLabel(it) }
        if (!entry.controllable) HintText(stringResource(Res.string.device_not_controllable))
        if (enabled && onFiles != null) FilesAction(onFiles)
    }
}

/** 首页最多列几台设备。 */
private const val HOME_DEVICES = 6

/** 窄屏两张卡片的间隔，竖线就在这里。 */
private val StackedGap = 38.dp

// 宽屏卡片的纵向排布：顶部留白 + 一行标题之后是 60dp 高的设备码 / 输入框，连线对齐它们的中线。
internal val HeroTopPadding = 22.dp
internal val HeroLabelHeight = 32.dp
internal val HeroMainHeight = 60.dp
private val HeroLineY = HeroTopPadding + HeroLabelHeight + HeroMainHeight / 2
