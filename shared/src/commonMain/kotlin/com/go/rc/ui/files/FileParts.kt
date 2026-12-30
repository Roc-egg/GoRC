package com.go.rc.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.protocol.file.PlaceKind
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_peer_putting
import gorc.shared.generated.resources.files_peer_taking
import gorc.shared.generated.resources.files_place_desktop
import gorc.shared.generated.resources.files_place_documents
import gorc.shared.generated.resources.files_place_downloads
import gorc.shared.generated.resources.files_place_home
import gorc.shared.generated.resources.files_place_photos
import gorc.shared.generated.resources.files_place_pictures
import gorc.shared.generated.resources.files_problem_busy
import gorc.shared.generated.resources.files_problem_canceled
import gorc.shared.generated.resources.files_problem_exists
import gorc.shared.generated.resources.files_problem_interrupted
import gorc.shared.generated.resources.files_problem_invalid
import gorc.shared.generated.resources.files_problem_no_access
import gorc.shared.generated.resources.files_problem_no_space
import gorc.shared.generated.resources.files_problem_not_found
import gorc.shared.generated.resources.files_problem_not_media
import gorc.shared.generated.resources.files_problem_read
import gorc.shared.generated.resources.files_problem_too_many
import gorc.shared.generated.resources.files_problem_write
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_disk
import gorc.shared.generated.resources.ic_download
import gorc.shared.generated.resources.ic_file
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_home
import gorc.shared.generated.resources.ic_image
import gorc.shared.generated.resources.ic_monitor
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

internal val FileProblem.label: StringResource
    get() =
        when (this) {
            FileProblem.CANCELED -> Res.string.files_problem_canceled
            FileProblem.NO_SPACE -> Res.string.files_problem_no_space
            FileProblem.READ_FAILED -> Res.string.files_problem_read
            FileProblem.WRITE_FAILED -> Res.string.files_problem_write
            FileProblem.NOT_FOUND -> Res.string.files_problem_not_found
            FileProblem.NO_ACCESS -> Res.string.files_problem_no_access
            FileProblem.EXISTS -> Res.string.files_problem_exists
            FileProblem.TOO_MANY -> Res.string.files_problem_too_many
            FileProblem.BUSY -> Res.string.files_problem_busy
            FileProblem.INVALID -> Res.string.files_problem_invalid
            FileProblem.NOT_MEDIA -> Res.string.files_problem_not_media
            FileProblem.INTERRUPTED -> Res.string.files_problem_interrupted
        }

internal val PlaceKind.icon: DrawableResource
    get() =
        when (this) {
            PlaceKind.HOME -> Res.drawable.ic_home
            PlaceKind.DESKTOP -> Res.drawable.ic_monitor
            PlaceKind.DOWNLOADS -> Res.drawable.ic_download
            PlaceKind.DOCUMENTS -> Res.drawable.ic_file
            PlaceKind.PICTURES, PlaceKind.PHOTOS -> Res.drawable.ic_image
            PlaceKind.DISK -> Res.drawable.ic_disk
            PlaceKind.FOLDER -> Res.drawable.ic_folder
        }

/** 常用文件夹用本机的语言写，不管对方的系统是什么语言；磁盘与不认识的种类用对方给的名字，为 null。 */
internal val PlaceKind.label: StringResource?
    get() =
        when (this) {
            PlaceKind.HOME -> Res.string.files_place_home
            PlaceKind.DESKTOP -> Res.string.files_place_desktop
            PlaceKind.DOWNLOADS -> Res.string.files_place_downloads
            PlaceKind.DOCUMENTS -> Res.string.files_place_documents
            PlaceKind.PICTURES -> Res.string.files_place_pictures
            PlaceKind.PHOTOS -> Res.string.files_place_photos
            PlaceKind.DISK, PlaceKind.FOLDER -> null
        }

/** 被控端看到的一句话：对方正在取走、放入什么（ADR-041）。 */
@Composable
internal fun peerTransferText(transfer: FileTransfer): String {
    val percent = if (transfer.totalBytes > 0) (transfer.doneBytes * 100 / transfer.totalBytes).toInt() else 0
    val text = if (transfer.incoming) Res.string.files_peer_putting else Res.string.files_peer_taking
    return stringResource(text, visibleName(transfer.name), "$percent%")
}

/** 文件类型的小方块图标。 */
@Composable
internal fun FileKindIcon(
    kind: FileKind,
    faded: Boolean,
    size: Dp = 24.dp,
) {
    val dark = GoRcTheme.palette.dark
    val tint = if (dark) lerp(kind.color, Color.White, 0.45f) else kind.color
    val alpha = if (faded) 0.5f else 1f
    Box(
        modifier =
            Modifier.size(size).background(
                kind.color.copy(alpha = (if (dark) 0.30f else 0.12f) * alpha),
                RoundedCornerShape(size * 0.3f),
            ),
        contentAlignment = Alignment.Center,
    ) {
        LineIcon(kind.icon, contentDescription = null, size = size * 0.66f, tint = tint.copy(alpha = alpha))
    }
}

/** 文件名：放不下时省略中间，扩展名总看得见。界面库的 MiddleEllipsis 在桌面上仍从末尾省略，所以拆成两段。 */
@Composable
internal fun FileNameText(
    name: String,
    style: TextStyle,
    color: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    val dot = name.lastIndexOf('.')
    val split = if (dot > 0 && name.length - dot <= MAX_EXTENSION_CHARS) dot else name.length
    Row(modifier = modifier) {
        Text(
            name.substring(0, split),
            style = style,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 中文与西文用不同的字体，行高不一样，要按基线对齐。
            modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
        )
        if (split < name.length) Text(name.substring(split), Modifier.alignByBaseline(), style = style, color = color, maxLines = 1)
    }
}

private const val MAX_EXTENSION_CHARS = 8

/** 勾选框的样子；点击由外层处理，触摸范围才够大。 */
@Composable
internal fun CheckMark(checked: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier =
            Modifier
                .size(17.dp)
                .then(
                    if (checked) {
                        Modifier.background(if (GoRcTheme.palette.dark) GoRcColors.DawnBlue else scheme.primary, shape)
                    } else {
                        Modifier.border(1.5.dp, scheme.outline.copy(alpha = 0.6f), shape)
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) LineIcon(Res.drawable.ic_check, contentDescription = null, size = 14.dp, tint = Color.White)
    }
}

/** 正从一栏拖向另一栏的文件；位置都相对整个界面的左上角。 */
@Stable
internal class FileDrag {
    var from by mutableStateOf<FilePaneState?>(null)
        private set
    var names by mutableStateOf<List<String>>(emptyList())
        private set
    var position by mutableStateOf(Offset.Zero)
    private val areas = mutableStateMapOf<FilePaneState, Rect>()

    /** 现在松手会放到哪一栏；还在原来那一栏上时为 null。 */
    val over: FilePaneState? by derivedStateOf {
        from?.let { source -> areas.entries.firstOrNull { it.key !== source && position in it.value }?.key }
    }

    fun start(
        pane: FilePaneState,
        name: String,
        at: Offset,
    ) {
        from = pane
        // 拖的是选中的之一就把选中的都带上。
        names = if (name in pane.selected) pane.selected.toList() else listOf(name)
        position = at
    }

    /** 结束拖动，返回放到了哪一栏。 */
    fun finish(): FilePaneState? = over.also { cancel() }

    fun cancel() {
        from = null
        names = emptyList()
    }

    fun area(pane: FilePaneState): Modifier = Modifier.onGloballyPositioned { areas[pane] = it.boundsInRoot() }
}

/** 从列表里的一行开始拖。鼠标按住就能拖；手指要先长按，不然和滚动列表分不清。 */
internal fun Modifier.dragsFile(
    drag: FileDrag,
    pane: FilePaneState,
    name: String,
    touch: Boolean,
    onDropped: (from: FilePaneState, names: List<String>) -> Unit,
): Modifier =
    composed {
        var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val dropped by rememberUpdatedState(onDropped)
        onPlaced { coordinates = it }.pointerInput(drag, pane, name, touch) {
            val start: (
                Offset,
            ) -> Unit = { at -> coordinates?.takeIf { it.isAttached }?.let { drag.start(pane, name, it.localToRoot(at)) } }
            val move: (PointerInputChange, Offset) -> Unit = { change, _ ->
                change.consume()
                coordinates?.takeIf { it.isAttached }?.let { drag.position = it.localToRoot(change.position) }
            }
            val end = {
                val names = drag.names
                if (drag.finish() != null) dropped(pane, names)
            }
            if (touch) {
                detectDragGesturesAfterLongPress(start, end, drag::cancel, move)
            } else {
                detectDragGestures(start, end, drag::cancel, move)
            }
        }
    }

/** 跟着鼠标走的小标签：拖的是什么、有几项。 */
@Composable
internal fun DragBadge(drag: FileDrag) {
    if (drag.from == null) return
    val names = drag.names
    Text(
        visibleName(names.first()).let { if (names.size > 1) "$it +${names.size - 1}" else it },
        style = MaterialTheme.typography.labelLarge,
        color = GoRcColors.OnHud,
        maxLines = 1,
        modifier =
            Modifier
                .offset { IntOffset(drag.position.x.roundToInt() + 12, drag.position.y.roundToInt() + 8) }
                .background(GoRcColors.Hud, CircleShape)
                .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** 列表右边的滚动条，可以拖；放得下时不出现。桌面以外的 Compose 没有现成的。 */
@Composable
internal fun BoxScope.ListScrollbar(list: LazyListState) {
    val scope = rememberCoroutineScope()
    val thumb by remember(list) {
        derivedStateOf {
            val info = list.layoutInfo
            val shown = info.visibleItemsInfo
            if (shown.isEmpty() || shown.size >= info.totalItemsCount) return@derivedStateOf null
            val size = shown.first().size.coerceAtLeast(1)
            val first = list.firstVisibleItemIndex + list.firstVisibleItemScrollOffset / size.toFloat()
            val visible = (info.viewportEndOffset - info.viewportStartOffset) / size.toFloat()
            Thumb(first / info.totalItemsCount, (visible / info.totalItemsCount).coerceIn(0.08f, 1f), info.totalItemsCount)
        }
    }
    val shape = thumb ?: return
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(12.dp)) {
        val track = with(LocalDensity.current) { maxHeight.toPx() }
        val current by rememberUpdatedState(shape)
        Box(
            Modifier
                .offset { IntOffset(0, (track * shape.start.coerceAtMost(1 - shape.length)).roundToInt()) }
                .height(maxHeight * shape.length)
                .width(12.dp)
                .draggable(
                    rememberDraggableState { moved ->
                        val index = ((current.start + moved / track) * current.items).coerceIn(0f, current.items - 1f)
                        scope.launch {
                            list.scrollToItem(
                                index.toInt(),
                                (
                                    (index % 1) *
                                        (
                                            list.layoutInfo.visibleItemsInfo
                                                .firstOrNull()
                                                ?.size ?: 0
                                        )
                                ).toInt(),
                            )
                        }
                    },
                    Orientation.Vertical,
                ).padding(horizontal = 3.dp, vertical = 2.dp)
                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.45f), CircleShape),
        )
    }
}

private class Thumb(
    val start: Float,
    val length: Float,
    val items: Int,
)
