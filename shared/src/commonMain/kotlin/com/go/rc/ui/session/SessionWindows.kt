package com.go.rc.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.go.rc.AppEnvironment
import com.go.rc.AppWindow
import com.go.rc.AppWindowScope
import com.go.rc.ConnectPurpose
import com.go.rc.ConnectRequest
import com.go.rc.ConnectStatus
import com.go.rc.PictureOverlay
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.QualityMode
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.session.link.LinkState
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.label
import com.go.rc.ui.connect.PasswordDialog
import com.go.rc.ui.devices.DeviceEntry
import com.go.rc.ui.files.FilesDevices
import com.go.rc.ui.files.FilesPage
import com.go.rc.ui.files.FilesWindowContent
import com.go.rc.ui.files.current
import com.go.rc.ui.files.listed
import com.go.rc.ui.home.RemoteDraft
import com.go.rc.ui.home.errorText
import com.go.rc.ui.home.progressText
import com.go.rc.ui.remote.RemoteScreen
import com.go.rc.ui.remote.SoundSwitch
import com.go.rc.ui.remote.TransferDot
import com.go.rc.ui.remote.audible
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_leave_confirm
import gorc.shared.generated.resources.files_leave_stay
import gorc.shared.generated.resources.files_leave_text
import gorc.shared.generated.resources.files_leave_title
import gorc.shared.generated.resources.files_window_title
import gorc.shared.generated.resources.home_action_files
import gorc.shared.generated.resources.home_connect_cancel
import gorc.shared.generated.resources.ic_add
import gorc.shared.generated.resources.ic_close
import gorc.shared.generated.resources.ic_mute
import gorc.shared.generated.resources.ic_sound
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.tabs_close
import gorc.shared.generated.resources.tabs_close_others
import gorc.shared.generated.resources.tabs_move
import gorc.shared.generated.resources.tabs_new
import gorc.shared.generated.resources.tabs_no_devices
import gorc.shared.generated.resources.tabs_other_address
import gorc.shared.generated.resources.tabs_reconnect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * 桌面上现在应当开着的窗口（ADR-042）：控制窗口、只传文件的窗口，以及从控制窗口里打开的文件窗口。
 *
 * 内容在各自的窗口里组合，不在主窗口的界面里，所以主题要各自套一遍。
 */
@Composable
internal fun sessionWindows(
    sessions: OpenSessions,
    devices: List<DeviceEntry>,
    environment: AppEnvironment,
    dark: Boolean,
    fontFamily: FontFamily?,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    sound: SoundSwitch,
    /** 在主窗口里连：要输入设备码或地址时。 */
    onShowMain: () -> Unit,
): List<AppWindow> {
    val localName = environment.deviceName ?: stringResource(environment.platform.label)
    val controlsWidth = (environment.windows?.controlsWidth ?: 0).dp
    val result = mutableListOf<AppWindow>()
    for (window in sessions.windows) {
        result +=
            AppWindow(
                key = window,
                kind = AppWindow.Kind.SESSION,
                title = window.active?.name.orEmpty(),
                dark = dark,
                requests = window.requests,
                onClose = { sessions.closeWindow(window) },
            ) { scope ->
                GoRcTheme(darkTheme = dark, fontFamily = fontFamily) {
                    SessionWindowContent(
                        window,
                        sessions,
                        devices,
                        scope,
                        qualityMode,
                        onQualityModeChange,
                        sound,
                        localName,
                        environment.platform,
                        controlsWidth,
                        onShowMain,
                    )
                }
            }
    }
    val opened = sessions.windows.flatMap { it.tabs }.filter { it.live?.showFiles == true }
    for (tab in opened + sessions.files) {
        val standalone = tab in sessions.files
        result +=
            AppWindow(
                key = tab to AppWindow.Kind.FILES,
                kind = AppWindow.Kind.FILES,
                title = stringResource(Res.string.files_window_title, tab.name),
                dark = dark,
                requests = tab.session?.fileRequests ?: 0,
                onClose = {
                    val session = tab.session
                    when {
                        !standalone -> session?.closeFiles()
                        session == null -> sessions.close(tab)
                        else -> session.requestLeave { sessions.close(tab) }
                    }
                },
            ) {
                GoRcTheme(darkTheme = dark, fontFamily = fontFamily) {
                    val live = tab.live
                    if (live != null) {
                        SessionFilesWindow(live, localName, environment.platform)
                        LeaveDialog(live)
                    } else {
                        TabPanel(tab, onClose = { sessions.close(tab) })
                    }
                }
            }
    }
    return result
}

@Composable
private fun SessionWindowContent(
    window: SessionWindow,
    sessions: OpenSessions,
    devices: List<DeviceEntry>,
    scope: AppWindowScope,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    sound: SoundSwitch,
    localName: String,
    localPlatform: DevicePlatform,
    controlsWidth: Dp,
    onShowMain: () -> Unit,
) {
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { if (focused) sessions.focused = window }
    val inFullscreen =
        scope.fullscreen
            ?.active
            ?.collectAsState()
            ?.value == true
    var menu by remember { mutableStateOf<TabMenu?>(null) }
    // 按在加号上时，菜单先因为点到了外面而关掉；随后的这一下点击不能又把它打开。
    var dismissedAt by remember { mutableStateOf<TimeMark?>(null) }
    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column {
            // 全屏时只看当前这一台，工具栏浮在画面上（docs/01 §8.2）。
            if (!inFullscreen) {
                TabStrip(window, controlsWidth, onSelect = {
                    window.active = it
                }, onClose = sessions::close, onMenu = { menu = it }, onNew = {
                    val justDismissed = dismissedAt?.let { it.elapsedNow() < REOPEN_GUARD } == true
                    if (!justDismissed) menu = TabMenu(null, it)
                }, newOpen = menu?.let { it.tab == null } == true, soundOn = sound.on)
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val tab = window.active
                val session = tab?.live
                key(tab, session) {
                    if (session != null) {
                        RemoteScreen(
                            session = session,
                            qualityMode = qualityMode,
                            onQualityModeChange = onQualityModeChange,
                            sound = sound,
                            onDisconnect = { sessions.close(tab) },
                            hasSystemBack = false,
                            fullscreen = scope.fullscreen,
                            overlay = scope.overlay,
                            windowControlsWidth = 0.dp,
                            localName = localName,
                            localPlatform = localPlatform,
                            inTab = true,
                        )
                    } else if (tab != null) {
                        TabPanel(tab, onClose = { sessions.close(tab) })
                    }
                }
            }
        }
        val opened = menu
        val overlay = scope.overlay
        if (opened != null && overlay != null && !inFullscreen) {
            val dismiss = {
                if (opened.tab == null) dismissedAt = TimeSource.Monotonic.markNow()
                menu = null
            }
            overlay.Menu(Modifier.menuAt(opened.at), dismiss) {
                val tab = opened.tab
                if (tab == null) {
                    NewTabMenu(sessions, devices, onOpen = { entry ->
                        dismiss()
                        RemoteDraft.forDevice(entry).target()?.let {
                            val request = ConnectRequest(it, entry.supported(ConnectPurpose.CONTROL), peerPlatform = entry.platform)
                            sessions.connect(window, request, entry.name, entry.platform, entry.key)
                        }
                    }, onOther = {
                        dismiss()
                        onShowMain()
                    })
                } else {
                    TabActions(tab, sessions, dismiss)
                }
            }
        }
    }
}

/** 菜单的左上角放在 [at]（像素），右边、下边放不下时往回挪。 */
private fun Modifier.menuAt(at: IntOffset) =
    layout { measurable, constraints ->
        val menu = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.maxWidth, constraints.maxHeight) {
            menu.place(
                at.x.coerceIn(0, maxOf(0, constraints.maxWidth - menu.width)),
                at.y.coerceIn(
                    0,
                    maxOf(
                        0,
                        constraints.maxHeight - menu.height,
                    ),
                ),
            )
        }
    }

/** 打开着的菜单：[tab] 为 null 是加号的，否则是那个标签的；[at] 为在窗口里的位置（像素）。 */
private class TabMenu(
    val tab: SessionTab?,
    val at: IntOffset,
)

@Composable
private fun TabStrip(
    window: SessionWindow,
    controlsWidth: Dp,
    onSelect: (SessionTab) -> Unit,
    onClose: (SessionTab) -> Unit,
    onMenu: (TabMenu) -> Unit,
    onNew: (IntOffset) -> Unit,
    newOpen: Boolean,
    soundOn: Boolean,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(TAB_STRIP_HEIGHT.dp)
                .background(MaterialTheme.colorScheme.background)
                .padding(start = controlsWidth + 12.dp, end = 10.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        window.tabs.forEach { tab ->
            key(tab) {
                TabItem(
                    tab,
                    active = tab === window.active,
                    soundOn = soundOn,
                    onSelect = { onSelect(tab) },
                    onClose = { onClose(tab) },
                    onMenu = { onMenu(TabMenu(tab, it)) },
                    modifier = Modifier.weight(1f, fill = false).widthIn(max = 210.dp),
                )
            }
        }
        var at by remember { mutableStateOf(IntOffset.Zero) }
        Box(
            modifier =
                Modifier.padding(start = 4.dp).onGloballyPositioned {
                    val position = it.positionInWindow()
                    at = IntOffset(position.x.toInt(), (position.y + it.size.height).toInt())
                },
        ) {
            IconAction(
                Res.drawable.ic_add,
                stringResource(Res.string.tabs_new),
                { onNew(at) },
                size = 30.dp,
                selected = newOpen,
            )
        }
    }
}

@Composable
private fun TabItem(
    tab: SessionTab,
    active: Boolean,
    soundOn: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onMenu: (IntOffset) -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val live = tab.live
    val state =
        live
            ?.link
            ?.state
            ?.collectAsState()
            ?.value
    val connecting = tab.connector.status.inProgress || state is LinkState.Connecting || state is LinkState.Reconnecting
    val broken = live == null && !connecting && tab.connector.passwordPrompt == null
    val transferring by
        remember(live) {
            live
                ?.files
                ?.transfers
                ?.transfers
                ?.map { it.listed().current() != null } ?: flowOf(false)
        }.collectAsState(false)
    val audio by (live?.link?.remoteAudio ?: NoAudio).collectAsState()
    val color =
        when {
            broken -> scheme.error
            active -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
    Row(
        modifier =
            modifier
                .fillMaxHeight()
                .clip(shape)
                .background(if (active) scheme.surface else scheme.background)
                .onGloballyPositioned { origin = it.positionInWindow() }
                .pointerInput(tab) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
                            val position = origin + event.changes.first().position
                            onMenu(IntOffset(position.x.toInt(), position.y.toInt()))
                        }
                    }
                }.clickable(role = Role.Tab, onClick = onSelect)
                .semantics { selected = active }
                .padding(start = 10.dp, end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(tab.platform, tab.tile, lit = !broken, size = 22.dp)
        Text(
            tab.name,
            color = color,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (active) FontWeight.SemiBold else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        // 只有正在看的这一台出声，小图标写明现在放没放。
        if (active && audio?.audible == true) {
            LineIcon(
                if (soundOn) Res.drawable.ic_sound else Res.drawable.ic_mute,
                contentDescription = null,
                size = 14.dp,
                tint = scheme.onSurfaceVariant,
            )
        }
        when {
            connecting -> CircularProgressIndicator(Modifier.size(13.dp), color = scheme.primary, strokeWidth = 2.dp)
            transferring -> TransferDot(Modifier)
        }
        val close = stringResource(Res.string.tabs_close, tab.name)
        Box(
            modifier =
                Modifier
                    .size(22.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .clickable(role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = close },
            contentAlignment = Alignment.Center,
        ) { LineIcon(Res.drawable.ic_close, contentDescription = null, size = 13.dp, tint = color) }
    }
}

/** 加号的菜单：没有连着的设备，点一台就在新标签里连。 */
@Composable
private fun NewTabMenu(
    sessions: OpenSessions,
    devices: List<DeviceEntry>,
    onOpen: (DeviceEntry) -> Unit,
    onOther: () -> Unit,
) {
    MenuPanel {
        val shown = devices.filter { entry -> entry.controllable && sessions.find { it.isPeerOf(entry) } == null }.take(MENU_DEVICES)
        shown.forEach { entry ->
            MenuItem(
                entry.name,
                onClick = { onOpen(entry) },
                leading = { DeviceTile(entry.platform, entry.key, lit = entry.nearby, size = 26.dp) },
            ) {
                entry.path?.let { HintText(stringResource(it.label)) }
            }
        }
        if (shown.isEmpty()) HintText(stringResource(Res.string.tabs_no_devices), Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
        HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), color = MaterialTheme.colorScheme.outlineVariant)
        MenuItem(stringResource(Res.string.tabs_other_address), onOther)
    }
}

@Composable
private fun TabActions(
    tab: SessionTab,
    sessions: OpenSessions,
    onDismiss: () -> Unit,
) {
    @Composable
    fun action(
        text: StringResource,
        run: () -> Unit,
    ) = MenuItem(stringResource(text), {
        onDismiss()
        run()
    })
    MenuPanel {
        if (sessions.canMove(tab)) action(Res.string.tabs_move) { sessions.moveToNewWindow(tab) }
        val live = tab.live
        if (live?.files != null) action(Res.string.home_action_files) { live.openFiles() }
        if (live == null && !tab.connector.status.inProgress) action(Res.string.tabs_reconnect, tab::connect)
        action(Res.string.remote_disconnect) { sessions.close(tab) }
        if (sessions.canMove(tab)) action(Res.string.tabs_close_others) { sessions.closeOthers(tab) }
    }
}

@Composable
private fun MenuPanel(content: @Composable () -> Unit) {
    Column(
        modifier =
            Modifier
                .width(272.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(PictureOverlay.CORNER_RADIUS.dp))
                .padding(6.dp),
    ) { content() }
}

@Composable
private fun MenuItem(
    text: String,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .clickable(role = Role.Button, onClick = onClick)
                .height(40.dp)
                .padding(horizontal = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** 标签里没有画面时：正在连、没连上、断开了。断开的标签留着，可以在原处重连。 */
@Composable
private fun TabPanel(
    tab: SessionTab,
    onClose: () -> Unit,
) {
    val connector = tab.connector
    connector.passwordPrompt?.let { PasswordDialog(it, onSubmit = connector::authenticate, onDismiss = onClose) }
    val status = connector.status
    val ended = tab.session?.let { session -> session.ended?.let { connector.endedStatus(session, it) } }
    Box(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            DeviceTile(tab.platform, tab.tile, lit = status.inProgress, size = 56.dp)
            Text(tab.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            val problem = if (status == ConnectStatus.Idle) ended else status
            val text = progressText(status) ?: problem?.let { errorText(it) }
            text?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 460.dp),
                )
            }
            if (status.inProgress) {
                AppButton(stringResource(Res.string.home_connect_cancel), onClose, tone = ButtonTone.SOFT, height = 42.dp)
            } else if (connector.passwordPrompt == null) {
                AppButton(stringResource(Res.string.tabs_reconnect), tab::connect, height = 42.dp)
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** 会话开着文件界面时要做的：第一次打开时读双方的文件夹，重新连上后再试一次。 */
@Composable
internal fun FilesEffects(session: RemoteSession) {
    val files = session.files ?: return
    val state =
        session.link
            ?.state
            ?.collectAsState()
            ?.value
    LaunchedEffect(files) { files.start() }
    LaunchedEffect(files, state is LinkState.Connected) { if (state is LinkState.Connected) files.onConnected() }
}

@Composable
private fun SessionFilesWindow(
    session: RemoteSession,
    localName: String,
    localPlatform: DevicePlatform,
) {
    val files = session.files ?: return
    FilesEffects(session)
    val path =
        (
            session.link
                ?.state
                ?.collectAsState()
                ?.value as? LinkState.Connected
        )?.path
    FilesWindowContent(files, session.filesDevices(localName, localPlatform), path)
}

/** 手机上只传文件的会话：整页就是文件，关掉就结束（ADR-042）。 */
@Composable
internal fun SessionFilesPage(
    session: RemoteSession,
    localName: String,
    localPlatform: DevicePlatform,
    hasSystemBack: Boolean,
    onClose: () -> Unit,
) {
    val files = session.files ?: return
    FilesEffects(session)
    FilesPage(files, session.filesDevices(localName, localPlatform), hasSystemBack, onClose = { session.requestLeave(onClose) })
    LeaveDialog(session)
}

@Composable
private fun LeaveDialog(session: RemoteSession) {
    val leave = session.pendingLeave ?: return
    val stay = { session.pendingLeave = null }
    AppDialog(onDismiss = stay) { _, _ ->
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(Res.string.files_leave_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(Res.string.files_leave_text),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(stringResource(Res.string.files_leave_confirm), leave, Modifier.weight(1f), tone = ButtonTone.SOFT)
                AppButton(stringResource(Res.string.files_leave_stay), stay, Modifier.weight(1f))
            }
        }
    }
}

internal fun RemoteSession.filesDevices(
    localName: String,
    localPlatform: DevicePlatform,
) = FilesDevices(localName, localPlatform, name, secure.peer.platform)

private const val TAB_STRIP_HEIGHT = 40

/** 加号的菜单里最多列几台；更多的在主窗口的“设备”页。 */
private const val MENU_DEVICES = 8

private val REOPEN_GUARD = 400.milliseconds

private val NoAudio: StateFlow<AudioStateKind?> = MutableStateFlow(null)
