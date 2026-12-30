package com.go.rc.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.core.protocol.file.FileInfo
import com.go.rc.core.protocol.file.FilePlace
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LabeledField
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.PlainField
import com.go.rc.ui.components.formatShortTime
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_access_open
import gorc.shared.generated.resources.files_back
import gorc.shared.generated.resources.files_cancel
import gorc.shared.generated.resources.files_create
import gorc.shared.generated.resources.files_empty
import gorc.shared.generated.resources.files_free
import gorc.shared.generated.resources.files_go_to
import gorc.shared.generated.resources.files_items
import gorc.shared.generated.resources.files_loading
import gorc.shared.generated.resources.files_modified
import gorc.shared.generated.resources.files_more
import gorc.shared.generated.resources.files_name
import gorc.shared.generated.resources.files_new_folder
import gorc.shared.generated.resources.files_new_folder_name
import gorc.shared.generated.resources.files_open_photos
import gorc.shared.generated.resources.files_problem_peer_access
import gorc.shared.generated.resources.files_refresh
import gorc.shared.generated.resources.files_retry
import gorc.shared.generated.resources.files_select_all
import gorc.shared.generated.resources.files_selected
import gorc.shared.generated.resources.files_selected_size
import gorc.shared.generated.resources.files_show_hidden
import gorc.shared.generated.resources.files_size
import gorc.shared.generated.resources.files_sort_by
import gorc.shared.generated.resources.files_truncated
import gorc.shared.generated.resources.files_up
import gorc.shared.generated.resources.ic_arrow_up
import gorc.shared.generated.resources.ic_back
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_chevron_down
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_folder_add
import gorc.shared.generated.resources.ic_more
import gorc.shared.generated.resources.ic_refresh
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * 一栏里的导航与文件列表：后退、上一级、位置、刷新、更多，下面是列表。外面的卡片、设备名与发送按钮由调用方放，
 * 桌面的两栏与手机的一整页共用。[touch] 时行高够手指点。[rowModifier] 给每一行加上拖动。
 */
@Composable
internal fun FileBrowserPane(
    state: FilePaneState,
    touch: Boolean,
    modifier: Modifier = Modifier,
    /** 对方是手机：系统不让访问多半是还没打开开关，说明去哪里打开。 */
    peerIsPhone: Boolean = false,
    /** 本机的相册还没有允许访问时，请用户允许。 */
    onAllowPhotos: (() -> Unit)? = null,
    rowModifier: (FileInfo) -> Modifier = { Modifier },
) {
    var creating by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        NavigationRow(state, touch, onCreateFolder = { creating = true })
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            // 窄了就不显示修改时间，把地方留给名字。
            val showDate = maxWidth >= 400.dp
            Column {
                if (!touch) ColumnHeader(state, showDate)
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val problem = state.problem
                    when {
                        problem != null -> {
                            val phoneAccess = peerIsPhone && problem == FileProblem.NO_ACCESS
                            Notice(stringResource(if (phoneAccess) Res.string.files_problem_peer_access else problem.label)) {
                                if (onAllowPhotos != null && problem == FileProblem.NO_ACCESS) {
                                    AppButton(stringResource(Res.string.files_access_open), onAllowPhotos, height = 36.dp)
                                } else {
                                    AppButton(
                                        stringResource(Res.string.files_retry),
                                        state::refresh,
                                        tone = ButtonTone.SOFT,
                                        height = 36.dp,
                                    )
                                }
                            }
                        }

                        state.listing == null -> {
                            Notice(stringResource(Res.string.files_loading))
                        }

                        state.rows.isEmpty() -> {
                            // iPhone 上 GoRC 自己的文件夹一开始是空的，要找的多半是照片。
                            val album =
                                state.places.firstOrNull { it.kind == PlaceKind.PHOTOS.code }?.takeIf {
                                    state.listing?.photos ==
                                        false
                                }
                            Notice(
                                stringResource(Res.string.files_empty),
                                album?.let {
                                    {
                                        AppButton(
                                            stringResource(Res.string.files_open_photos),
                                            { state.open(it.path) },
                                            tone = ButtonTone.SOFT,
                                            height = 36.dp,
                                        )
                                    }
                                },
                            )
                        }

                        else -> {
                            FileList(state, touch, showDate, rowModifier)
                        }
                    }
                    if (state.loading && state.listing != null) LoadingHint(Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }
    if (creating) {
        NewFolderDialog(onCreate = {
            creating = false
            state.createFolder(it)
        }, onDismiss = { creating = false })
    }
}

@Composable
private fun NavigationRow(
    state: FilePaneState,
    touch: Boolean,
    onCreateFolder: () -> Unit,
) {
    val button = if (touch) 40.dp else 32.dp
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!touch) {
            IconAction(Res.drawable.ic_back, stringResource(Res.string.files_back), state::back, size = button, enabled = state.canGoBack)
        }
        IconAction(Res.drawable.ic_arrow_up, stringResource(Res.string.files_up), state::up, size = button, enabled = state.canGoUp)
        LocationButton(state, button, Modifier.weight(1f).padding(horizontal = 4.dp))
        IconAction(
            Res.drawable.ic_refresh,
            stringResource(Res.string.files_refresh),
            state::refresh,
            size = button,
            enabled = !state.loading,
        )
        if (!touch) {
            IconAction(
                Res.drawable.ic_folder_add,
                stringResource(Res.string.files_new_folder),
                onCreateFolder,
                size = button,
                enabled = state.canCreateFolder,
            )
        }
        Box {
            var open by remember { mutableStateOf(false) }
            IconAction(Res.drawable.ic_more, stringResource(Res.string.files_more), { open = true }, size = button)
            MoreMenu(state, touch, open, onCreateFolder) { open = false }
        }
    }
}

/** 触屏上没有列标题，新建文件夹、全选与排序都收在这里。 */
@Composable
private fun MoreMenu(
    state: FilePaneState,
    touch: Boolean,
    open: Boolean,
    onCreateFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    @Composable
    fun item(
        text: String,
        checked: Boolean = false,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) = DropdownMenuItem(
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        onClick = {
            onDismiss()
            onClick()
        },
        enabled = enabled,
        trailingIcon = if (checked) ({ LineIcon(Res.drawable.ic_check, contentDescription = null, size = 17.dp) }) else null,
    )
    DropdownMenu(open, onDismiss, shape = RoundedCornerShape(16.dp), containerColor = MaterialTheme.colorScheme.surface) {
        if (touch) {
            item(stringResource(Res.string.files_new_folder), enabled = state.canCreateFolder, onClick = onCreateFolder)
            item(stringResource(Res.string.files_select_all), checked = state.allSelected, onClick = state::toggleAll)
            HorizontalDivider()
            FileColumn.entries.forEach { column ->
                item(stringResource(Res.string.files_sort_by, stringResource(column.label)), checked = state.sort.column == column) {
                    state.sort = state.sort.toggled(column)
                }
            }
            HorizontalDivider()
        }
        item(stringResource(Res.string.files_show_hidden), checked = state.showHidden, onClick = state::toggleHidden)
    }
}

private val FileColumn.label: StringResource
    get() =
        when (this) {
            FileColumn.NAME -> Res.string.files_name
            FileColumn.MODIFIED -> Res.string.files_modified
            FileColumn.SIZE -> Res.string.files_size
        }

/** 位置：正好是常用文件夹时写它的名字，否则写完整路径。点开可以去别的位置，也能直接输入路径。 */
@Composable
private fun LocationButton(
    state: FilePaneState,
    height: Dp,
    modifier: Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val here = state.path
    val place = state.places.firstOrNull { it.path == here }
    // 相册里的路径是编出来的，写成“相册 / 最近项目”。
    val album = state.places.firstOrNull { it.kind == PlaceKind.PHOTOS.code && here?.startsWith(it.path) == true }
    val scheme = MaterialTheme.colorScheme
    BoxWithConstraints(modifier = modifier) {
        val width = maxWidth
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(11.dp))
                    .background(scheme.surfaceVariant)
                    .clickable(role = Role.Button) {
                        state.refreshPlaces()
                        open = true
                    }.height(height)
                    .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val kind = (place ?: album)?.let { PlaceKind.of(it.kind) }
            LineIcon(kind?.icon ?: Res.drawable.ic_folder, contentDescription = null, size = 17.dp, tint = scheme.onSurfaceVariant)
            Text(
                when {
                    place != null -> placeName(place)
                    album != null && here != null -> "${placeName(album)} / ${visibleName(here.removePrefix(album.path))}"
                    else -> visibleName(here.orEmpty())
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                // 路径的末尾最要紧。
                overflow = TextOverflow.StartEllipsis,
                modifier = Modifier.weight(1f),
            )
            LineIcon(Res.drawable.ic_chevron_down, contentDescription = null, size = 17.dp, tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp), containerColor = scheme.surface) {
            var typed by remember { mutableStateOf(here.orEmpty()) }
            val go: (String) -> Unit = {
                open = false
                if (it.isNotBlank()) state.open(it.trim())
            }
            PlainField(
                value = typed,
                onValueChange = { typed = it },
                label = stringResource(Res.string.files_go_to),
                placeholder = stringResource(Res.string.files_go_to),
                height = 38.dp,
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { go(typed) }),
                modifier = Modifier.width(width.coerceAtLeast(240.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
            )
            state.places.forEach { item ->
                val current = item.path == here
                DropdownMenuItem(
                    text = {
                        Text(
                            placeName(item),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (current) FontWeight.SemiBold else null,
                            color = if (current) scheme.primary else scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 240.dp),
                        )
                    },
                    leadingIcon = {
                        LineIcon(PlaceKind.of(item.kind).icon, contentDescription = null, size = 18.dp, tint = scheme.onSurfaceVariant)
                    },
                    trailingIcon =
                        item.free?.let { free -> { HintText(stringResource(Res.string.files_free, formatBytes(free))) } },
                    onClick = { go(item.path) },
                )
            }
        }
    }
}

@Composable
internal fun placeName(place: FilePlace): String = PlaceKind.of(place.kind).label?.let { stringResource(it) } ?: visibleName(place.name)

/** 文件夹在按钮上的叫法：常用文件夹用它的名字，其余用路径的最后一级。 */
@Composable
internal fun FilePaneState.folderLabel(): String = path?.let { placeLabel(it) ?: visibleName(folderName(it)) }.orEmpty()

/** 正好是常用文件夹或磁盘时用它的名字。 */
@Composable
internal fun FilePaneState.placeLabel(path: String): String? = places.firstOrNull { it.path == path }?.let { placeName(it) }

@Composable
private fun ColumnHeader(
    state: FilePaneState,
    showDate: Boolean,
) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(modifier = Modifier.fillMaxWidth().height(30.dp).padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        CheckCell(state.allSelected, stringResource(Res.string.files_select_all), touch = false, onToggle = state::toggleAll)
        Spacer(Modifier.width(32.dp))
        SortLabel(state, FileColumn.NAME, Modifier.weight(1f))
        if (showDate) SortLabel(state, FileColumn.MODIFIED, Modifier.width(DATE_WIDTH))
        SortLabel(state, FileColumn.SIZE, Modifier.width(SIZE_WIDTH), alignEnd = true)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun SortLabel(
    state: FilePaneState,
    column: FileColumn,
    modifier: Modifier,
    alignEnd: Boolean = false,
) {
    val active = state.sort.column == column
    val arrow = if (active) (if (state.sort.descending) " ↓" else " ↑") else ""
    Box(modifier = modifier, contentAlignment = if (alignEnd) Alignment.CenterEnd else Alignment.CenterStart) {
        Text(
            stringResource(column.label) + arrow,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (active) FontWeight.SemiBold else null,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier =
                Modifier
                    .clip(
                        RoundedCornerShape(6.dp),
                    ).clickable { state.sort = state.sort.toggled(column) }
                    .padding(vertical = 4.dp),
        )
    }
}

@Composable
private fun FileList(
    state: FilePaneState,
    touch: Boolean,
    showDate: Boolean,
    rowModifier: (FileInfo) -> Modifier,
) {
    val list = rememberLazyListState()
    // 换了文件夹从头看起；刷新时不动。
    LaunchedEffect(state.path) { list.scrollToItem(0) }
    Box(modifier = Modifier.fillMaxSize().alpha(if (state.loading) 0.5f else 1f)) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
            items(state.rows, key = { it.name }) { file ->
                FileRow(
                    file = file,
                    selected = file.name in state.selected,
                    touch = touch,
                    showDate = showDate,
                    onToggle = { state.toggle(file.name) },
                    onOpen = { if (file.folder) state.enter(file.name) else state.toggle(file.name) },
                    modifier = rowModifier(file),
                )
            }
            if (state.listing?.truncated == true) {
                item { HintText(stringResource(Res.string.files_truncated), Modifier.padding(14.dp)) }
            }
        }
        if (!touch) ListScrollbar(list)
    }
}

/** 对方可能要想一会儿（几千张照片、慢的网络磁盘）：不说一声，看着就像没点着。很快就好的不闪一下。 */
@Composable
private fun LoadingHint(modifier: Modifier) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(400)
        shown = true
    }
    if (!shown) return
    HintText(
        stringResource(Res.string.files_loading),
        modifier
            .padding(14.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** 点勾选框选中；点其余地方，文件夹进去、文件选中。 */
@Composable
private fun FileRow(
    file: FileInfo,
    selected: Boolean,
    touch: Boolean,
    showDate: Boolean,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val name = visibleName(file.name)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(if (selected) scheme.primaryContainer else scheme.surface)
                .clickable(onClick = onOpen)
                .height(if (touch) 52.dp else 34.dp)
                .padding(end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CheckCell(selected, name, touch, onToggle)
        FileKindIcon(FileKind.of(file.name, file.folder), faded = file.hidden, size = if (touch) 32.dp else 24.dp)
        val time = file.modified?.let { formatShortTime(it) }
        Column(modifier = Modifier.weight(1f).padding(start = if (touch) 12.dp else 8.dp, end = 8.dp)) {
            FileNameText(name, MaterialTheme.typography.bodyMedium, if (file.hidden) scheme.onSurfaceVariant else scheme.onSurface)
            if (touch && time != null) NumberText(time, size = 12, color = scheme.onSurfaceVariant)
        }
        if (showDate && !touch) NumberText(time.orEmpty(), Modifier.width(DATE_WIDTH), size = 12, color = scheme.onSurfaceVariant)
        Box(modifier = Modifier.width(SIZE_WIDTH), contentAlignment = Alignment.CenterEnd) {
            NumberText(file.size?.let(::formatBytes) ?: "", size = 12, color = scheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CheckCell(
    checked: Boolean,
    label: String,
    touch: Boolean,
    onToggle: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxHeight()
                .width(if (touch) 52.dp else 40.dp)
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
                .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { CheckMark(checked) }
}

/** 列表的位置上的一段说明。 */
@Composable
internal fun Notice(
    text: String,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        action?.invoke()
    }
}

/** 一栏下面的“8 项”“已选 2 项 · 412 MB”。 */
@Composable
internal fun FilePaneState.summary(): String {
    val bytes = selectedBytes
    return when {
        listing == null -> ""
        selected.isEmpty() -> stringResource(Res.string.files_items, "${rows.size}")
        bytes == null -> stringResource(Res.string.files_selected, "${selected.size}")
        else -> stringResource(Res.string.files_selected_size, "${selected.size}", formatBytes(bytes))
    }
}

@Composable
private fun NewFolderDialog(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val submit = { if (name.isNotBlank()) onCreate(name.trim()) }
    AppDialog(onDismiss, maxWidth = 380.dp) { _, _ ->
        Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(stringResource(Res.string.files_new_folder), style = MaterialTheme.typography.titleMedium)
            LabeledField(
                label = stringResource(Res.string.files_new_folder_name),
                value = name,
                onValueChange = { name = it },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                fieldModifier = Modifier.focusRequester(focus),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(stringResource(Res.string.files_cancel), onDismiss, Modifier.weight(1f), tone = ButtonTone.SOFT)
                AppButton(stringResource(Res.string.files_create), submit, Modifier.weight(1f), enabled = name.isNotBlank())
            }
        }
    }
}

/** 拖到上面时描一圈，表示松手就放到这里。 */
@Composable
internal fun Modifier.dropHighlight(
    active: Boolean,
    shape: RoundedCornerShape,
): Modifier = if (active) border(2.dp, MaterialTheme.colorScheme.primary, shape) else this

private val DATE_WIDTH = 104.dp
private val SIZE_WIDTH = 72.dp
