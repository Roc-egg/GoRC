package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.QualityMode
import com.go.rc.core.session.link.InputSender
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.PathMark
import com.go.rc.ui.components.label
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_title
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_chevron_right
import gorc.shared.generated.resources.ic_command
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_fullscreen
import gorc.shared.generated.resources.ic_fullscreen_exit
import gorc.shared.generated.resources.ic_keyboard
import gorc.shared.generated.resources.ic_monitor
import gorc.shared.generated.resources.ic_mouse_right
import gorc.shared.generated.resources.ic_pointer
import gorc.shared.generated.resources.ic_power
import gorc.shared.generated.resources.ic_touch
import gorc.shared.generated.resources.remote_collapse
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.remote_displays
import gorc.shared.generated.resources.remote_expand
import gorc.shared.generated.resources.remote_fullscreen
import gorc.shared.generated.resources.remote_fullscreen_exit
import gorc.shared.generated.resources.remote_keyboard
import gorc.shared.generated.resources.remote_mode_direct
import gorc.shared.generated.resources.remote_mode_trackpad
import gorc.shared.generated.resources.remote_picture_menu
import gorc.shared.generated.resources.remote_privacy
import gorc.shared.generated.resources.remote_right_click
import gorc.shared.generated.resources.remote_sound
import gorc.shared.generated.resources.remote_special_keys
import gorc.shared.generated.resources.remote_stats
import gorc.shared.generated.resources.remote_view_only_badge
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * 触屏主控的会话工具栏（docs/01 §8.2），原则是不挡画面：
 *
 * - 画面旁边的黑边放得下时，工具栏就停在黑边里、一直显示（竖屏看电脑在画面下方，横屏在右侧），一点也不压画面。
 * - 放不下时（画面占满屏幕、放大了、弹出了键盘）浮在画面上；手指一碰画面就收成贴边的细条，要用时点一下。
 *
 * [picture] 为画面在屏幕上的位置，还没有画面时为 null。[pictureTouches] 每次碰到画面加 1。[input] 为 null（仅查看）时没有
 * 输入相关的按钮。[statsLine] 不为 null 表示打开了统计：展开时显示 [stats] 整块，碰到画面后收成这一行。
 */
@Composable
internal fun TouchToolbar(
    status: SessionStatus,
    controls: SessionControls,
    input: InputSender?,
    mode: TouchInputMode,
    onModeChange: (TouchInputMode) -> Unit,
    pointer: TouchPointer,
    onShowKeyboard: () -> Unit,
    picture: Rect?,
    pictureTouches: Int,
    statsLine: String?,
    stats: @Composable (Modifier) -> Unit,
) {
    var expanded by remember { mutableStateOf(true) }
    var statsExpanded by remember { mutableStateOf(true) }
    LaunchedEffect(pictureTouches) {
        if (pictureTouches > 0) {
            expanded = false
            statsExpanded = false
        }
    }
    LaunchedEffect(statsLine == null) { statsExpanded = true }
    val buttons: @Composable () -> Unit = {
        ToolbarButtons(controls, input, mode, onModeChange, pointer, onShowKeyboard)
    }
    val navigation: (@Composable () -> Unit)? =
        controls.androidInput?.let { { AndroidNavigationButtons(it, size = BUTTON_SIZE, tint = GoRcColors.OnHud) } }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val margins = safeMargins()
        val space = with(LocalDensity.current) { picture?.let { freeSpace(it, maxWidth, maxHeight, margins) } } ?: FreeSpace()
        val safe =
            Modifier
                .fillMaxSize()
                .padding(start = margins.left, top = margins.top, end = margins.right, bottom = margins.bottom)
        val dock =
            when {
                space.below >= DOCK_SIZE -> ToolbarDock.BELOW

                space.right >= DOCK_SIZE -> ToolbarDock.RIGHT

                // 横着拿时摄像头可能正好在右边，占掉了位置。
                space.left >= DOCK_SIZE -> ToolbarDock.LEFT

                else -> ToolbarDock.OVERLAY
            }
        // 原来停在黑边里，弹出键盘或放大画面后放不下了：直接收成细条，不要突然展开盖在画面上。
        // 刚进出全屏、屏幕还在转的时候除外：要看得到刚才点的那个按钮，再点一次就换回去。
        var docked by remember { mutableStateOf(false) }
        var turning by remember { mutableStateOf(false) }
        LaunchedEffect(controls.fullscreen) {
            expanded = true
            turning = true
            delay(TURNING_MILLIS)
            turning = false
        }
        LaunchedEffect(dock) {
            if (dock == ToolbarDock.OVERLAY && docked && !turning) expanded = false
            docked = dock != ToolbarDock.OVERLAY
        }
        Box(modifier = safe) {
            when (dock) {
                ToolbarDock.BELOW -> {
                    // 贴着画面下沿，拇指够得到；系统导航键放得下就另起一行。
                    val twoRows = navigation != null && space.below >= DOCK_SIZE * 2
                    val offset = with(LocalDensity.current) { checkNotNull(picture).bottom.toDp() } - margins.top
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = offset + DOCK_GAP),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                            if (!twoRows) navigation?.invoke()
                            buttons()
                        }
                        if (twoRows) Row { navigation?.invoke() }
                    }
                }

                ToolbarDock.RIGHT -> {
                    Column(
                        modifier = Modifier.align(Alignment.CenterEnd).width(space.right).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) { buttons() }
                    // 画面居中，左边的黑边与右边一样宽。
                    if (navigation != null) {
                        Column(
                            modifier = Modifier.align(Alignment.CenterStart).width(space.right),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) { navigation() }
                    }
                }

                ToolbarDock.LEFT -> {
                    Column(
                        modifier = Modifier.align(Alignment.CenterStart).width(space.left).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        navigation?.invoke()
                        buttons()
                    }
                }

                ToolbarDock.OVERLAY -> {
                    if (expanded) {
                        Column(
                            modifier =
                                Modifier
                                    .align(Alignment.CenterEnd)
                                    .padding(12.dp)
                                    .hudSurface()
                                    .verticalScroll(rememberScrollState())
                                    .padding(4.dp),
                        ) {
                            buttons()
                            HudButton(Res.drawable.ic_chevron_right, stringResource(Res.string.remote_collapse), { expanded = false })
                        }
                        if (navigation != null) {
                            Row(
                                modifier =
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(12.dp)
                                        .hudSurface()
                                        .padding(horizontal = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) { navigation() }
                        }
                    } else {
                        EdgeHandle(this@BoxWithConstraints.maxHeight - margins.top - margins.bottom, onClick = { expanded = true })
                    }
                }
            }
            // 状态：上方黑边放得下就一直显示；否则只在展开时显示。出了问题（重连、没有画面）总要看得到。
            val roomAbove = space.above >= STATUS_HEIGHT
            val showStatus = status.problem != null || roomAbove || (dock == ToolbarDock.OVERLAY && expanded)
            Column(
                modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = if (roomAbove) 4.dp else 12.dp, end = 72.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showStatus) StatusPill(status)
                when {
                    statsLine == null -> Unit
                    statsExpanded -> stats(Modifier)
                    else -> StatsLine(statsLine, onClick = { statsExpanded = true })
                }
            }
        }
    }
}

private enum class ToolbarDock { BELOW, RIGHT, LEFT, OVERLAY }

/** 画面四周、去掉系统栏与刘海之后还空着的宽度。 */
private class FreeSpace(
    val above: Dp = 0.dp,
    val below: Dp = 0.dp,
    val left: Dp = 0.dp,
    val right: Dp = 0.dp,
)

private class Margins(
    val left: Dp,
    val top: Dp,
    val right: Dp,
    val bottom: Dp,
)

/** 系统栏、刘海与软键盘占用的部分。键盘弹出时下方黑边被盖住，工具栏自动改到别处。 */
@Composable
private fun safeMargins(): Margins {
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.ime)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    return with(density) {
        Margins(
            insets.getLeft(density, direction).toDp(),
            insets.getTop(density).toDp(),
            insets.getRight(density, direction).toDp(),
            insets.getBottom(density).toDp(),
        )
    }
}

private fun Density.freeSpace(
    picture: Rect,
    width: Dp,
    height: Dp,
    margins: Margins,
): FreeSpace =
    FreeSpace(
        above = picture.top.toDp() - margins.top,
        below = height - margins.bottom - picture.bottom.toDp(),
        left = picture.left.toDp() - margins.left,
        right = width - margins.right - picture.right.toDp(),
    )

/** 断开、输入方式、右键、键盘、特殊按键、画质与显示器、全屏；放在横排或竖排里都行。 */
@Composable
private fun ToolbarButtons(
    controls: SessionControls,
    input: InputSender?,
    mode: TouchInputMode,
    onModeChange: (TouchInputMode) -> Unit,
    pointer: TouchPointer,
    onShowKeyboard: () -> Unit,
) {
    HudButton(
        Res.drawable.ic_power,
        stringResource(Res.string.remote_disconnect),
        controls.onDisconnect,
        tint = GoRcColors.HudDanger,
    )
    if (input != null) {
        val trackpad = mode == TouchInputMode.TRACKPAD
        HudButton(
            if (trackpad) Res.drawable.ic_pointer else Res.drawable.ic_touch,
            stringResource(if (trackpad) Res.string.remote_mode_trackpad else Res.string.remote_mode_direct),
            onClick = {
                pointer.rightClickNext = false
                onModeChange(if (trackpad) TouchInputMode.DIRECT else TouchInputMode.TRACKPAD)
            },
            selected = true,
        )
        // 控制 Android 时右键就是“返回”，已经有单独的按钮。
        if (controls.androidInput == null) {
            HudButton(
                Res.drawable.ic_mouse_right,
                stringResource(Res.string.remote_right_click),
                onClick = { pointer.toolbarRightClick(mode, input) },
                selected = pointer.rightClickNext,
            )
        }
        HudButton(Res.drawable.ic_keyboard, stringResource(Res.string.remote_keyboard), onShowKeyboard)
        Box {
            var open by remember { mutableStateOf(false) }
            HudButton(Res.drawable.ic_command, stringResource(Res.string.remote_special_keys), { open = true })
            SpecialKeysMenu(input, open) { open = false }
        }
    }
    Box {
        var open by remember { mutableStateOf(false) }
        HudButton(Res.drawable.ic_monitor, stringResource(Res.string.remote_picture_menu), { open = true })
        PictureMenu(controls, open) { open = false }
    }
    controls.onOpenFiles?.let { open ->
        Box {
            HudButton(Res.drawable.ic_folder, stringResource(Res.string.files_title), open)
            if (controls.transferring) TransferDot(Modifier.align(Alignment.BottomEnd))
        }
    }
    controls.onToggleFullscreen?.let { toggle ->
        HudButton(
            if (controls.fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen,
            stringResource(if (controls.fullscreen) Res.string.remote_fullscreen_exit else Res.string.remote_fullscreen),
            toggle,
            selected = controls.fullscreen,
        )
    }
}

/** 浮在画面上的底：图标之间的空隙也要接住触摸，否则会漏到下面的画面上，变成一次点击。 */
private fun Modifier.hudSurface(): Modifier =
    background(GoRcColors.Hud, CircleShape).pointerInput(Unit) { detectTapGestures { } }.clip(CircleShape)

/** 收起后贴在右边缘的细条：只有几个 dp 宽、半透明，可以上下拖开；触摸范围比看到的宽一些。 */
@Composable
private fun BoxScope.EdgeHandle(
    height: Dp,
    onClick: () -> Unit,
) {
    var offset by remember { mutableFloatStateOf(0f) }
    val limit = with(LocalDensity.current) { ((height - HANDLE_HEIGHT) / 2).toPx() }.coerceAtLeast(0f)
    val label = stringResource(Res.string.remote_expand)
    Box(
        modifier =
            Modifier
                .align(Alignment.CenterEnd)
                .offset { IntOffset(0, offset.coerceIn(-limit, limit).roundToInt()) }
                .size(HANDLE_TOUCH_WIDTH, HANDLE_HEIGHT)
                .draggable(
                    rememberDraggableState { offset = (offset + it).coerceIn(-limit, limit) },
                    orientation = Orientation.Vertical,
                ).clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ).semantics { contentDescription = label },
        contentAlignment = Alignment.CenterEnd,
    ) {
        // 深色描边加浅色芯，亮的、暗的画面上都看得见。
        Box(
            Modifier
                .padding(end = 2.dp)
                .size(7.dp, HANDLE_HEIGHT - 12.dp)
                .background(Color.Black.copy(alpha = 0.35f), CircleShape)
                .padding(1.5.dp)
                .background(Color.White.copy(alpha = 0.55f), CircleShape),
        )
    }
}

/** 收起的统计：一行小字，点一下展开整块。 */
@Composable
private fun StatsLine(
    text: String,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(CircleShape)
                .background(GoRcColors.Hud.copy(alpha = 0.6f))
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 4.dp),
    ) { NumberText(text, size = 12, color = GoRcColors.OnHud) }
}

/** 工具栏图标的触摸尺寸（docs/05 §4）。 */
private val BUTTON_SIZE = 48.dp

/** 黑边至少这么宽才放工具栏：图标加上与画面之间的空隙。 */
private val DOCK_SIZE = 54.dp
private val DOCK_GAP = 4.dp

/** 转屏最多要多久。 */
private const val TURNING_MILLIS = 1_500L
private val STATUS_HEIGHT = 46.dp
private val HANDLE_HEIGHT = 56.dp
private val HANDLE_TOUCH_WIDTH = 22.dp

@Composable
private fun StatusPill(status: SessionStatus) {
    Row(
        modifier = Modifier.background(GoRcColors.Hud, CircleShape).heightIn(min = 38.dp).padding(start = 5.dp, end = 15.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(status.platform, status.peerName, lit = true, modifier = Modifier.clip(CircleShape), size = 28.dp)
        Text(
            status.peerName,
            color = GoRcColors.OnHud,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).widthIn(max = 200.dp),
        )
        if (status.viewOnly) HintText(stringResource(Res.string.remote_view_only_badge), color = GoRcColors.OnHudMuted)
        if (status.problem != null) {
            HintText(status.problem, color = GoRcColors.OnHudMuted)
        } else if (status.path != null) {
            // 浮层恒为深底，链路颜色取深色主题那一档；形状已经区分了三种链路，这里省去文字。
            PathMark(status.path, color = GoRcColors.OnHud)
            status.roundTripMillis?.let { NumberText("${formatMillis(it)} ms", size = 13, color = GoRcColors.OnHud) }
        }
    }
}

/** 画质、显示器与统计收在一个菜单里：手机横屏的高度放不下更多图标。 */
@Composable
private fun PictureMenu(
    controls: SessionControls,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    @Composable
    fun item(
        text: String,
        checked: Boolean,
        onClick: () -> Unit,
    ) {
        DropdownMenuItem(
            text = { Text(text) },
            trailingIcon =
                if (checked) {
                    (
                        {
                            LineIcon(
                                Res.drawable.ic_check,
                                null,
                                size = 18.dp,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    )
                } else {
                    null
                },
            onClick = {
                onClick()
                onDismiss()
            },
        )
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        QualityMode.entries.forEach { mode ->
            item(stringResource(mode.label), mode == controls.qualityMode) { controls.onQualityModeChange(mode) }
        }
        controls.displays?.let { list ->
            HorizontalDivider()
            list.displays.forEach { display ->
                item("${stringResource(Res.string.remote_displays)} ${display.index + 1}", display.index == list.active) {
                    if (display.index != list.active) controls.onSelectDisplay(display.index)
                }
            }
        }
        HorizontalDivider()
        controls.privacyOn?.let { on ->
            item(stringResource(Res.string.remote_privacy), on) { controls.onPrivacyChange(!on) }
        }
        controls.sound?.let { sound -> item(stringResource(Res.string.remote_sound), sound.on) { sound.onChange(!sound.on) } }
        item(stringResource(Res.string.remote_stats), controls.showStats, controls.onToggleStats)
    }
}

@Composable
private fun HudButton(
    icon: DrawableResource,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = GoRcColors.OnHud,
    selected: Boolean = false,
) {
    Box(
        modifier =
            modifier
                .size(BUTTON_SIZE)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(3.dp)
                .then(if (selected) Modifier.background(AccentGradient, CircleShape) else Modifier),
        contentAlignment = Alignment.Center,
    ) { LineIcon(icon, contentDescription, size = 21.dp, tint = if (selected) Color.White else tint) }
}
