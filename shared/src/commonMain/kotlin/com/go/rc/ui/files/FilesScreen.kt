package com.go.rc.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.PathLabel
import com.go.rc.ui.components.Segmented
import com.go.rc.ui.components.Tag
import com.go.rc.ui.components.card
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_access_needed
import gorc.shared.generated.resources.files_access_open
import gorc.shared.generated.resources.files_close
import gorc.shared.generated.resources.files_delete
import gorc.shared.generated.resources.files_drop_here
import gorc.shared.generated.resources.files_fetch
import gorc.shared.generated.resources.files_fetch_to
import gorc.shared.generated.resources.files_import
import gorc.shared.generated.resources.files_peer
import gorc.shared.generated.resources.files_send
import gorc.shared.generated.resources.files_send_to
import gorc.shared.generated.resources.files_this_device
import gorc.shared.generated.resources.files_title
import gorc.shared.generated.resources.files_transfers_idle
import gorc.shared.generated.resources.files_transfers_idle_touch
import gorc.shared.generated.resources.ic_add
import gorc.shared.generated.resources.ic_arrow_left
import gorc.shared.generated.resources.ic_arrow_right
import gorc.shared.generated.resources.ic_close
import gorc.shared.generated.resources.ic_trash
import org.jetbrains.compose.resources.stringResource

/** 两台设备的名字与平台，显示在各自那一栏上。 */
internal class FilesDevices(
    val localName: String,
    val localPlatform: DevicePlatform,
    val peerName: String,
    val peerPlatform: DevicePlatform,
)

/**
 * 桌面的文件传输窗口里的内容（docs/01 §8.2）：左边本机、右边对方，下面是传输列表。可以从一栏拖到另一栏，也可以从系统的
 * 文件管理器拖进来。
 */
@Composable
internal fun FilesWindowContent(
    state: FilesState,
    devices: FilesDevices,
    path: ConnectionPath?,
) {
    val window = checkNotNull(state.host.window)
    var hovering by remember { mutableStateOf(false) }
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .then(window.dropTarget({ hovering = it }, state::send)),
    ) {
        // 界面铺到标题栏下面时（macOS）自己写标题，让开左上角的按钮。
        if (window.controlsWidth > 0) {
            Row(
                modifier = Modifier.fillMaxWidth().height(44.dp).padding(start = window.controlsWidth.dp + 20.dp, end = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.files_title), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                path?.let { PathLabel(it) }
            }
        } else {
            Spacer(Modifier.height(14.dp))
        }
        DualPanes(
            state,
            devices,
            touch = false,
            externalDrag = hovering,
            idle = stringResource(Res.string.files_transfers_idle),
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 触屏的文件页（docs/01 §8.2），盖住会话画面。手机上一次看一栏，上面切换；平板上放得下就两栏并排。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FilesPage(
    state: FilesState,
    devices: FilesDevices,
    hasSystemBack: Boolean,
    onClose: () -> Unit,
) {
    // 会话页的软键盘可能还开着，会挡住半页。
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) {
        focus.clearFocus()
        keyboard?.hide()
    }
    // 传着的时候不能自动锁屏：锁了以后手机系统很快就会暂停应用，文件就断了。
    val transferring =
        state.transfers.transfers
            .collectAsState()
            .value
            .listed()
            .current() != null
    // 接住漏过来的触摸，不能点到下面的远程画面。
    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxSize()
                .then(if (transferring) Modifier.keepScreenOn() else Modifier)
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(Unit) { detectTapGestures { } }
                .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        if (maxWidth >= 760.dp && maxHeight >= 480.dp) {
            BackHandler(enabled = hasSystemBack, onBack = onClose)
            Column {
                PageHeader(state, showImport = true, onClose = onClose)
                DualPanes(
                    state,
                    devices,
                    touch = true,
                    externalDrag = false,
                    idle = stringResource(Res.string.files_transfers_idle),
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            SinglePane(state, devices, short = maxHeight < 480.dp, hasSystemBack, onClose)
        }
    }
}

@Composable
private fun PageHeader(
    state: FilesState,
    showImport: Boolean,
    onClose: () -> Unit,
    /** 横着拿的手机高度不够，把切换两边的按钮挪到标题这一行。 */
    title: @Composable () -> Unit = { Text(stringResource(Res.string.files_title), style = MaterialTheme.typography.titleMedium) },
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(54.dp).padding(start = 18.dp, end = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f)) { title() }
        val granted by state.host.granted.collectAsState()
        // 选中的文件复制进自己的文件夹，不进相册。
        if (showImport && granted && state.host.importer != null && state.local.listing?.photos != true) {
            AppButton(
                stringResource(Res.string.files_import),
                state::import,
                tone = ButtonTone.SOFT,
                height = 36.dp,
                icon = Res.drawable.ic_add,
            )
        }
        IconAction(Res.drawable.ic_close, stringResource(Res.string.files_close), onClose, size = 44.dp)
    }
}

@Composable
private fun DualPanes(
    state: FilesState,
    devices: FilesDevices,
    touch: Boolean,
    /** 正从系统的文件管理器拖着文件经过。 */
    externalDrag: Boolean,
    idle: String,
    modifier: Modifier,
) {
    val drag = remember(state) { FileDrag() }
    val transfers by state.transfers.transfers.collectAsState()
    val rows = transfers.listed()
    val granted by state.host.granted.collectAsState()
    val onDropped: (FilePaneState, List<String>) -> Unit = { from, names ->
        if (from === state.local) {
            from.path?.let { state.send(it, names) }
        } else {
            state.fetch(names)
        }
    }
    Box(modifier = modifier) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val sides = listOf(state.local, state.remote)
                sides.forEach { pane ->
                    val local = pane === state.local
                    val receiving = pane.canReceive && (drag.over === pane || (externalDrag && !local))
                    val shape = RoundedCornerShape(20.dp)
                    val rowModifier: (FileInfo) -> Modifier = { Modifier.dragsFile(drag, pane, it.name, touch, onDropped) }
                    Column(
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .card(shape)
                                .clip(shape)
                                .dropHighlight(receiving, shape)
                                .then(drag.area(pane)),
                    ) {
                        PaneTitle(
                            name = if (local) devices.localName else devices.peerName,
                            platform = if (local) devices.localPlatform else devices.peerPlatform,
                            tag = stringResource(if (local) Res.string.files_this_device else Res.string.files_peer),
                        )
                        if (local && !granted) {
                            AccessNotice(state)
                        } else {
                            FileBrowserPane(
                                pane,
                                touch,
                                Modifier.weight(1f),
                                !local && devices.peerPlatform.isPhone,
                                photosRequest(state, local),
                                rowModifier,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 9.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                HintText(
                                    if (receiving) stringResource(Res.string.files_drop_here, pane.folderLabel()) else pane.summary(),
                                    Modifier.weight(1f),
                                )
                                DeleteButton(pane)
                                MoveButton(state, fromLocal = local, modifier = Modifier)
                            }
                            DeleteDialog(
                                pane,
                                if (local) devices.localName else devices.peerName,
                                if (local) devices.localPlatform else devices.peerPlatform,
                            )
                        }
                    }
                }
            }
            val shape = RoundedCornerShape(20.dp)
            Column(modifier = Modifier.fillMaxWidth().card(shape).clip(shape)) {
                TransferList(state, rows, idle, Modifier.heightIn(max = 168.dp))
            }
        }
        DragBadge(drag)
    }
}

@Composable
private fun PaneTitle(
    name: String,
    platform: DevicePlatform,
    tag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(platform, name, lit = true, size = 32.dp)
        Text(
            name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Tag(tag)
    }
}

/** “发送到‘资料’”“取回到‘下载’”：写明放到哪里。没有选中，或另一栏还没打开文件夹时点不了。 */
@Composable
private fun MoveButton(
    state: FilesState,
    fromLocal: Boolean,
    modifier: Modifier,
    large: Boolean = false,
) {
    val from = if (fromLocal) state.local else state.remote
    val to = if (fromLocal) state.remote else state.local
    val enabled = from.selected.isNotEmpty() && from.path != null && to.canReceive
    val label = to.folderLabel().let { if (it.length > MAX_LABEL_CHARS) it.take(MAX_LABEL_CHARS - 1) + "…" else it }
    AppButton(
        when {
            label.isEmpty() -> stringResource(if (fromLocal) Res.string.files_send else Res.string.files_fetch)
            else -> stringResource(if (fromLocal) Res.string.files_send_to else Res.string.files_fetch_to, label)
        },
        { if (fromLocal) state.sendSelected() else state.fetchSelected() },
        modifier = modifier,
        tone = if (enabled) ButtonTone.ACCENT else ButtonTone.SOFT,
        enabled = enabled,
        height = if (large) 48.dp else 36.dp,
        icon = if (fromLocal) Res.drawable.ic_arrow_right else Res.drawable.ic_arrow_left,
    )
}

@Composable
private fun DeleteButton(
    pane: FilePaneState,
    large: Boolean = false,
) {
    if (pane.deletes == null) return
    IconAction(
        Res.drawable.ic_trash,
        stringResource(Res.string.files_delete),
        pane::askToDelete,
        size = if (large) 48.dp else 36.dp,
        enabled = pane.selected.isNotEmpty(),
    )
}

@Composable
private fun AccessNotice(state: FilesState) {
    Notice(stringResource(Res.string.files_access_needed)) {
        AppButton(stringResource(Res.string.files_access_open), state.host::requestAccess, height = 42.dp)
    }
}

/** 本机的相册被系统挡着时，请用户允许的办法。 */
@Composable
private fun photosRequest(
    state: FilesState,
    local: Boolean,
): (() -> Unit)? {
    val blocked by state.host.photosBlocked.collectAsState()
    return if (local && blocked) state.host::requestPhotos else null
}

/** 手机：上面切换两边，中间是文件，下面是一行进度与发送按钮。点进度换成传输列表。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SinglePane(
    state: FilesState,
    devices: FilesDevices,
    short: Boolean,
    hasSystemBack: Boolean,
    onClose: () -> Unit,
) {
    var local by remember { mutableStateOf(false) }
    var showTransfers by remember { mutableStateOf(false) }
    val transfers by state.transfers.transfers.collectAsState()
    val rows = transfers.listed()
    val granted by state.host.granted.collectAsState()
    val pane = if (local) state.local else state.remote
    // 传输列表清空了就回到文件。
    LaunchedEffect(rows.isEmpty()) { if (rows.isEmpty()) showTransfers = false }
    BackHandler(enabled = hasSystemBack) {
        when {
            showTransfers -> showTransfers = false
            pane.canGoBack -> pane.back()
            else -> onClose()
        }
    }
    val sides: @Composable (Modifier) -> Unit = { modifier ->
        Segmented(
            options = listOf(stringResource(Res.string.files_this_device), devices.peerName.take(MAX_NAME_CHARS)),
            selected = if (local) 0 else 1,
            onSelect = {
                local = it == 0
                showTransfers = false
            },
            modifier = modifier,
        )
    }
    Column(modifier = Modifier.fillMaxSize()) {
        val importing = local && !showTransfers
        if (short) {
            PageHeader(state, importing, onClose) { sides(Modifier) }
        } else {
            PageHeader(state, importing, onClose)
            sides(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp))
        }
        val shape = RoundedCornerShape(20.dp)
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .card(shape)
                    .clip(shape),
        ) {
            when {
                showTransfers -> {
                    TransferList(state, rows, stringResource(Res.string.files_transfers_idle_touch), Modifier.weight(1f))
                }

                local && !granted -> {
                    AccessNotice(state)
                }

                else -> {
                    Spacer(Modifier.height(10.dp))
                    FileBrowserPane(
                        pane,
                        touch = true,
                        Modifier.weight(1f),
                        !local && devices.peerPlatform.isPhone,
                        photosRequest(state, local),
                    )
                }
            }
        }
        if (rows.isNotEmpty()) TransferStrip(rows, short, showTransfers) { showTransfers = !showTransfers }
        if (granted) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (short) 9.dp else 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HintText(pane.summary(), if (short) Modifier.weight(1f) else Modifier)
                DeleteButton(pane, large = !short)
                DeleteDialog(
                    pane,
                    if (local) devices.localName else devices.peerName,
                    if (local) devices.localPlatform else devices.peerPlatform,
                )
                MoveButton(state, fromLocal = local, modifier = if (short) Modifier else Modifier.weight(1f), large = !short)
            }
        } else if (!local) {
            // 在看对方那一边时也要说明为什么取不回来。
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HintText(stringResource(Res.string.files_access_needed), Modifier.weight(1f))
                AppButton(stringResource(Res.string.files_access_open), state.host::requestAccess, height = 42.dp)
            }
        } else {
            Spacer(Modifier.height(14.dp))
        }
    }
}

/** 手机上的一行进度：正在传什么、到哪了。 */
@Composable
private fun TransferStrip(
    rows: List<FileTransfer>,
    /** 只留一行。 */
    short: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val current = rows.current()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 10.dp)
                .clip(shape)
                .background(if (expanded) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FileNameText(
                current?.let { transferName(it) } ?: transfersSummary(rows),
                MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            if (current != null) HintText(if (short) transferStatus(current) else transfersSummary(rows))
        }
        if (current != null && current.totalBytes > 0) ProgressBar(current.doneBytes / current.totalBytes.toFloat())
        if (current != null && !short) HintText(transferStatus(current))
    }
}

private val DevicePlatform.isPhone
    get() = this == DevicePlatform.ANDROID || this == DevicePlatform.HARMONY_OS || this == DevicePlatform.IOS

private const val MAX_LABEL_CHARS = 14
private const val MAX_NAME_CHARS = 16
