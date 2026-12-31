package com.go.rc.ui.controlled

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.go.rc.controlled.ControlledIndicator
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.files.peerTransferText
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.controlled_audio
import gorc.shared.generated.resources.controlled_banner
import gorc.shared.generated.resources.controlled_banner_files
import gorc.shared.generated.resources.controlled_collapse
import gorc.shared.generated.resources.controlled_collapsed
import gorc.shared.generated.resources.controlled_collapsed_files
import gorc.shared.generated.resources.controlled_collapsed_files_only
import gorc.shared.generated.resources.controlled_disconnect
import gorc.shared.generated.resources.ic_chevron_right
import gorc.shared.generated.resources.ic_sound
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.compose.resources.stringResource
import kotlin.math.ceil

/** 桌面的会话浮条（docs/01 §7.4）：会话状态由共享代码写入，窗口由 [ControlledFloatingBar] 显示。 */
class DesktopControlledIndicator : ControlledIndicator {
    /** [filesOnly]：对方只传文件，看不到屏幕（ADR-042）。 */
    internal data class Peer(
        val name: String,
        val filesOnly: Boolean,
    )

    private val mutablePeer = MutableStateFlow<Peer?>(null)
    internal val peer: StateFlow<Peer?> = mutablePeer.asStateFlow()

    private val mutableTransfer = MutableStateFlow<FileTransfer?>(null)
    internal val transfer: StateFlow<FileTransfer?> = mutableTransfer.asStateFlow()

    private val mutableDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val disconnectRequests: Flow<Unit> = mutableDisconnects.asSharedFlow()

    override fun onSessionChanged(
        peerName: String?,
        filesOnly: Boolean,
    ) {
        mutablePeer.value = peerName?.let { Peer(it, filesOnly) }
    }

    private val mutableSound = MutableStateFlow(false)
    internal val sound: StateFlow<Boolean> = mutableSound.asStateFlow()

    override fun onSoundSharing(sharing: Boolean) {
        mutableSound.value = sharing
    }

    override fun onFileTransfer(transfer: FileTransfer?) {
        mutableTransfer.value = transfer
    }

    internal fun requestDisconnect() {
        mutableDisconnects.tryEmit(Unit)
    }
}

/**
 * 被控期间置顶在屏幕上方的小窗口。信任的设备可以免确认连接（ADR-027），应用窗口最小化时它是唯一的提示。不抢键盘焦点：
 * 对方正在往别的窗口里打字。
 *
 * 展开时显示对方名称与“断开”，几秒后自动收成写着“被控中”的小标记，不长期挡住屏幕，点一下再展开；两种样子都可以拖开。
 * 没有任何办法让它完全消失，否则就成了隐蔽的控制（ADR-030）。
 */
@Composable
fun ControlledFloatingBar(indicator: DesktopControlledIndicator) {
    val current by indicator.peer.collectAsState()
    val peer = current ?: return
    GoRcTheme {
        val title = stringResource(if (peer.filesOnly) Res.string.controlled_banner_files else Res.string.controlled_banner, peer.name)
        Window(
            onCloseRequest = {},
            state = rememberWindowState(position = WindowPosition(Alignment.TopCenter), size = DpSize.Unspecified),
            title = title,
            undecorated = true,
            transparent = true,
            resizable = false,
            focusable = false,
            alwaysOnTop = true,
        ) {
            val transfer by indicator.transfer.collectAsState()
            val sound by indicator.sound.collectAsState()
            var expanded by remember(peer) { mutableStateOf(true) }
            // 对方开始传文件时也展开一次，让坐在电脑前的人看到传的是什么。
            LaunchedEffect(transfer != null) { if (transfer != null) expanded = true }
            val interactions = remember { MutableInteractionSource() }
            val hovered by interactions.collectIsHoveredAsState()
            LaunchedEffect(expanded, hovered) {
                // 鼠标停在上面多半是要点“断开”，不能这时候收走。
                if (expanded && !hovered) {
                    delay(AUTO_COLLAPSE_MILLIS)
                    expanded = false
                }
            }
            val density = LocalDensity.current
            WindowDraggableArea {
                // 按内容的实际大小调整窗口，中心与上沿不动，收起、展开时不会跳到别处。
                Box(
                    modifier =
                        Modifier
                            .wrapContentSize(Alignment.TopCenter, unbounded = true)
                            .hoverable(interactions)
                            .onSizeChanged { size -> window.resizeAroundTop(with(density) { size.width.toDp() to size.height.toDp() }) },
                ) {
                    if (expanded) {
                        ExpandedBar(
                            title,
                            detail = transfer?.let { peerTransferText(it) },
                            sound = sound,
                            onCollapse = { expanded = false },
                            onDisconnect = indicator::requestDisconnect,
                        )
                    } else {
                        val label =
                            when {
                                peer.filesOnly -> Res.string.controlled_collapsed_files_only
                                transfer != null -> Res.string.controlled_collapsed_files
                                else -> Res.string.controlled_collapsed
                            }
                        CollapsedBar(title, stringResource(label), onExpand = { expanded = true })
                    }
                }
            }
        }
    }
}

private fun ComposeWindow.resizeAroundTop(size: Pair<Dp, Dp>) {
    val width = ceil(size.first.value).toInt()
    val height = ceil(size.second.value).toInt()
    if (width <= 0 || height <= 0 || (width == this.width && height == this.height)) return
    val centered = if (isShowing) x + (this.width - width) / 2 else x
    // 拖到屏幕边上再展开时会变宽，收回到这块屏幕里，“断开”才点得到。
    val screen = graphicsConfiguration?.bounds
    val left = if (screen != null) centered.coerceIn(screen.x, maxOf(screen.x, screen.x + screen.width - width)) else centered
    setBounds(left, y, width, height)
}

/** 固定用深底：浮在任何窗口、任何壁纸上都要看得清，不随深浅色变化。 */
@Composable
internal fun ExpandedBar(
    title: String,
    /** 正在传的文件；没有时为 null。 */
    detail: String?,
    /** 正在把本机播放的声音传给对方。 */
    sound: Boolean,
    onCollapse: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .background(GoRcColors.Hud, RoundedCornerShape(25.dp))
                .padding(start = 18.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).background(GoRcColors.HudDanger, CircleShape))
        if (sound) LineIcon(Res.drawable.ic_sound, stringResource(Res.string.controlled_audio), size = 17.dp, tint = GoRcColors.OnHud)
        Column(modifier = Modifier.widthIn(max = 360.dp)) {
            Text(
                title,
                color = GoRcColors.OnHud,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                Text(
                    detail,
                    color = GoRcColors.OnHudMuted,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconAction(
            Res.drawable.ic_chevron_right,
            stringResource(Res.string.controlled_collapse),
            onClick = onCollapse,
            modifier = Modifier.rotate(-90f),
            size = 32.dp,
            tint = GoRcColors.OnHudMuted,
        )
        AppButton(stringResource(Res.string.controlled_disconnect), onClick = onDisconnect, tone = ButtonTone.DANGER_SOLID, height = 36.dp)
    }
}

@Composable
internal fun CollapsedBar(
    title: String,
    label: String,
    onExpand: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .clip(CircleShape)
                .background(GoRcColors.Hud)
                .clickable(role = Role.Button, onClickLabel = title, onClick = onExpand)
                .padding(horizontal = 9.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).background(GoRcColors.HudDanger, CircleShape))
        Text(
            label,
            color = GoRcColors.OnHud,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

/** 会话开始（或点开）后展开这么久，够看清是谁在控制。 */
private const val AUTO_COLLAPSE_MILLIS = 6_000L
