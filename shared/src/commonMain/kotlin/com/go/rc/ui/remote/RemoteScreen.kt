package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.go.rc.FullscreenHost
import com.go.rc.PictureOverlay
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.QualityMode
import com.go.rc.core.model.SessionPermission
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.protocol.CaptureStateKind
import com.go.rc.core.protocol.ControlMessage
import com.go.rc.core.protocol.InputObstacle
import com.go.rc.core.session.link.ClipboardCard
import com.go.rc.core.session.link.InputSender
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.PathLabel
import com.go.rc.ui.components.SafetyDigits
import com.go.rc.ui.components.Segmented
import com.go.rc.ui.components.Tag
import com.go.rc.ui.components.label
import com.go.rc.ui.files.FilesPage
import com.go.rc.ui.files.current
import com.go.rc.ui.files.listed
import com.go.rc.ui.session.FilesEffects
import com.go.rc.ui.session.RemoteSession
import com.go.rc.ui.session.filesDevices
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.theme.HeroGradient
import com.go.rc.ui.theme.heroGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_title
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_fullscreen
import gorc.shared.generated.resources.ic_fullscreen_exit
import gorc.shared.generated.resources.ic_mute
import gorc.shared.generated.resources.ic_privacy
import gorc.shared.generated.resources.ic_shield
import gorc.shared.generated.resources.ic_sound
import gorc.shared.generated.resources.ic_stats
import gorc.shared.generated.resources.remote_back_again
import gorc.shared.generated.resources.remote_capture_consent
import gorc.shared.generated.resources.remote_capture_failed
import gorc.shared.generated.resources.remote_capture_permission
import gorc.shared.generated.resources.remote_capture_unavailable
import gorc.shared.generated.resources.remote_capture_unsupported
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.remote_displays
import gorc.shared.generated.resources.remote_fullscreen
import gorc.shared.generated.resources.remote_fullscreen_exit
import gorc.shared.generated.resources.remote_input_blocked
import gorc.shared.generated.resources.remote_input_elevated
import gorc.shared.generated.resources.remote_input_secure
import gorc.shared.generated.resources.remote_input_unresponsive
import gorc.shared.generated.resources.remote_link_connecting
import gorc.shared.generated.resources.remote_privacy_off
import gorc.shared.generated.resources.remote_privacy_on
import gorc.shared.generated.resources.remote_reconnecting
import gorc.shared.generated.resources.remote_secure_established
import gorc.shared.generated.resources.remote_sound_failed
import gorc.shared.generated.resources.remote_sound_off
import gorc.shared.generated.resources.remote_sound_on
import gorc.shared.generated.resources.remote_sound_permission
import gorc.shared.generated.resources.remote_sound_unsupported
import gorc.shared.generated.resources.remote_stats
import gorc.shared.generated.resources.remote_view_only_badge
import gorc.shared.generated.resources.remote_waiting_video
import gorc.shared.generated.resources.safety_number_label
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import kotlin.time.TimeSource

/**
 * 远程会话页（docs/01-product-design.md §8.2）。
 *
 * 进入本页时 [session] 的端到端加密握手已经完成；它的媒体连接在加密会话上建立，
 * 核对 DTLS 指纹后画面由原生引擎直接渲染到平台图层（[RemoteVideoSurface]），视频帧不经过 Kotlin。
 *
 * 桌面与浏览器：工具栏在画面上方，统计浮在画面右上角，全屏时工具栏也浮着（[FullscreenBar]）。画面盖在界面之上，
 * 叠放的 Compose 内容看不见（Spike S3），要经 [PictureOverlay] 与 [FullscreenHost]。触屏：画面铺满，工具栏放在画面旁边的黑边里，放不下时才浮在画面上（[TouchToolbar]）。
 *
 * 被控端有多块显示器时可以选“显示器 1 2 …”（1 为主显示器，其余按桌面上从左到右，docs/04 §7），画面与键鼠一起切换。
 * 对方是 Android 时多出“返回 / 主页 / 最近任务”（全面屏手机没有这几个键，用鼠标很难划出系统手势）。
 * 是不是“仅查看”以被控端实际授予的权限为准（没有操控权限即为仅查看）。
 * [windowControlsWidth] 为左上角被系统窗口按钮占用的宽度（macOS）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun RemoteScreen(
    session: RemoteSession,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    sound: SoundSwitch,
    onDisconnect: () -> Unit,
    /** 本机系统有返回键或返回手势。 */
    hasSystemBack: Boolean,
    fullscreen: FullscreenHost?,
    overlay: PictureOverlay?,
    windowControlsWidth: Dp,
    localName: String,
    localPlatform: DevicePlatform,
    /** 在控制窗口的标签里（桌面，ADR-042）：设备名写在标签上，工具栏不再重复；文件在单独的窗口里。 */
    inTab: Boolean = false,
) {
    val link = session.link
    val remotePlatform = session.secure.peer.platform
    val safetyNumber = session.secure.safetyNumber
    val viewOnly = SessionPermission.CONTROL_INPUT !in session.secure.granted
    val state by (link?.state ?: NoLink).collectAsState()
    val connected = state as? LinkState.Connected
    val reconnecting = state as? LinkState.Reconnecting
    // 重连（ADR-025）后换成新的连接：画面组件与统计都跟着当前这一代。
    val current = link?.current?.collectAsState()?.value
    val remoteVideo by (link?.remoteVideo ?: NoVideo).collectAsState()
    val remoteStats by (link?.remoteStats ?: NoStreamStats).collectAsState()
    val remoteDisplays by (link?.remoteDisplays ?: NoDisplays).collectAsState()
    // 从中继换到直连（ADR-033）时新连接已经有画面，不能先闪一下“等待画面”。
    var firstFrame by remember(current) { mutableStateOf((current?.peer?.videoStats()?.framesDecoded ?: 0L) > 0) }
    // 对方采集没有开始（多半是 macOS 没有屏幕录制权限）：画面区说明原因，不只给一块黑屏。
    val remoteCapture by (link?.remoteCapture ?: NoCapture).collectAsState()
    val captureProblem =
        when (remoteCapture) {
            // Android 每次、Linux 第一次都要对方在系统弹窗里允许，是正常的等待，不是缺权限。
            CaptureStateKind.PERMISSION_REQUIRED -> {
                when (remotePlatform) {
                    DevicePlatform.ANDROID, DevicePlatform.LINUX -> Res.string.remote_capture_consent
                    else -> Res.string.remote_capture_permission
                }
            }

            CaptureStateKind.UNSUPPORTED -> {
                Res.string.remote_capture_unsupported
            }

            CaptureStateKind.FAILED -> {
                Res.string.remote_capture_failed
            }

            CaptureStateKind.STREAMING, null -> {
                null
            }
        }?.takeIf { !firstFrame }
    // 对方的系统不接受键鼠（多半是 Windows 上管理员权限的窗口在最前面）：说明原因与对方该怎么做，免得以为是连接坏了。
    // 说明只显示一会儿，不一直挡着画面；工具栏上的短提示留到恢复为止。
    val obstacle by (link?.remoteObstacle ?: NoObstacle).collectAsState()
    var explainObstacle by remember(obstacle) { mutableStateOf(true) }
    LaunchedEffect(obstacle) {
        delay(OBSTACLE_NOTICE_MILLIS)
        explainObstacle = false
    }
    val obstacleNotice =
        when (obstacle) {
            InputObstacle.NONE -> null
            InputObstacle.ELEVATED_WINDOW -> Res.string.remote_input_elevated
            InputObstacle.SECURE_DESKTOP -> Res.string.remote_input_secure
            InputObstacle.UNRESPONSIVE -> Res.string.remote_input_unresponsive
        }?.takeIf { explainObstacle && connected != null }
    // 对方的声音（ADR-045）：放不出来时说明原因与对方该怎么做，同样只显示一会儿。
    val audio by (link?.remoteAudio ?: NoAudio).collectAsState()
    var explainAudio by remember(audio) { mutableStateOf(true) }
    LaunchedEffect(audio) {
        delay(OBSTACLE_NOTICE_MILLIS)
        explainAudio = false
    }
    val audioNotice =
        when (audio) {
            AudioStateKind.PERMISSION_REQUIRED -> Res.string.remote_sound_permission
            AudioStateKind.UNSUPPORTED -> Res.string.remote_sound_unsupported
            AudioStateKind.FAILED -> Res.string.remote_sound_failed
            AudioStateKind.PLAYING, AudioStateKind.OFF, null -> null
        }?.takeIf { explainAudio && sound.on && connected != null }
    val privacy by (link?.remotePrivacy ?: NoPrivacy).collectAsState()
    // 文件传输：对方授予了、两边都支持时才有入口。界面关掉后照样在传，再打开时还在原来的文件夹。
    val files = session.files
    val filesAvailable by (files?.transfers?.available ?: NoFiles).collectAsState()
    val transferring by remember(files) {
        files?.transfers?.transfers?.map { it.listed().current() != null } ?: flowOf(false)
    }.collectAsState(false)
    // 复制粘贴文件（ADR-044）进行到哪一步，只有电脑之间有。
    val clipboardFiles = link?.clipboardFiles
    val clipboardCard by (clipboardFiles?.card ?: NoClipboardCard).collectAsState()
    val showStats = session.showStats
    // 触屏主控（B8）：输入方式与软键盘。
    var touchMode by remember { mutableStateOf(TouchInputMode.TRACKPAD) }
    var keyboardRequests by remember { mutableIntStateOf(0) }
    val viewport = remember(link) { Viewport() }
    val pointer = remember(link) { TouchPointer() }
    var pictureTouches by remember { mutableIntStateOf(0) }
    val stats = rememberSessionStats(link, current, connected != null)
    // 解出第一帧之前提示“等待画面”；统计只是读计数，轮询代价很小。
    LaunchedEffect(current, connected != null) {
        if (current == null || connected == null) return@LaunchedEffect
        while (!firstFrame) {
            firstFrame = current.peer.videoStats().framesDecoded > 0
            if (!firstFrame) delay(FIRST_FRAME_POLL_MILLIS)
        }
    }
    // 不正常（还没画面、在重连）时说明情况，正常时显示链路与往返。
    val problem =
        when {
            reconnecting != null -> stringResource(Res.string.remote_reconnecting, reconnecting.attempt.toString())
            connected == null -> stringResource(Res.string.remote_link_connecting)
            captureProblem != null -> stringResource(Res.string.remote_capture_unavailable)
            !firstFrame -> stringResource(Res.string.remote_waiting_video)
            obstacle != InputObstacle.NONE -> stringResource(Res.string.remote_input_blocked)
            else -> null
        }
    val status = SessionStatus(session.name, remotePlatform, viewOnly, problem, connected?.path, stats.latency?.roundTripMillis)
    // 全屏（docs/01 §8.2）。手机的方向跟着对方的画面：控制电脑横过来，控制竖着的手机保持竖屏，对方转屏时跟着转。
    val inFullscreen = fullscreen?.active?.collectAsState()?.value == true
    val portrait = viewport.video.height > viewport.video.width
    val currentPortrait by rememberUpdatedState(portrait)
    val toggleFullscreen: (FullscreenHost) -> Unit = { if (it.active.value) it.exit() else it.enter(currentPortrait) }
    if (fullscreen != null) {
        LaunchedEffect(portrait) { if (fullscreen.active.value) fullscreen.enter(portrait) }
        LaunchedEffect(fullscreen) { fullscreen.toggles.collect { toggleFullscreen(fullscreen) } }
        // 画面区域的形状变了，之前的缩放与平移不再合适。
        LaunchedEffect(inFullscreen) { viewport.reset() }
        DisposableEffect(fullscreen) {
            fullscreen.onSessionShown(true)
            onDispose {
                fullscreen.exit()
                fullscreen.onSessionShown(false)
            }
        }
    }
    val controls =
        SessionControls(
            displays = remoteDisplays?.takeIf { it.displays.size > 1 },
            onSelectDisplay = { link?.selectDisplay(it) },
            qualityMode = qualityMode,
            onQualityModeChange = onQualityModeChange,
            showStats = showStats,
            onToggleStats = { session.showStats = !showStats },
            privacyOn = privacy?.takeIf { it.available && !viewOnly }?.active,
            onPrivacyChange = { link?.setPrivacyScreen(it) },
            androidInput = current?.input?.takeIf { remotePlatform == DevicePlatform.ANDROID },
            onDisconnect = onDisconnect,
            fullscreen = inFullscreen,
            onToggleFullscreen = fullscreen?.let { { toggleFullscreen(it) } },
            showFiles = session.showFiles,
            transferring = transferring,
            onOpenFiles = if (filesAvailable) session::openFiles else null,
            sound = sound.takeIf { audio != null },
            soundWorks = audio?.audible == true,
        )

    // 系统的返回：控制 Android 时替对方按“返回”；其余情况连按两次才断开——在触控板上滑动时很容易从屏幕边缘误触返回手势。
    var leaving by remember { mutableStateOf(false) }
    LaunchedEffect(leaving) {
        if (!leaving) return@LaunchedEffect
        delay(LEAVE_CONFIRM_MILLIS)
        leaving = false
    }
    BackHandler(enabled = hasSystemBack) {
        val remoteBack = controls.androidInput?.takeIf { connected != null && captureProblem == null }
        when {
            remoteBack != null -> remoteBack.androidBack()
            inFullscreen -> fullscreen.exit()
            leaving -> onDisconnect()
            else -> leaving = true
        }
    }

    val picture: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier = modifier) {
            when {
                connected != null && captureProblem != null -> {
                    // 对方不会有画面：不放画面组件（桌面的原生图层会盖住文字），只说明原因与对方该怎么做。
                    CanvasMessage(stringResource(captureProblem))
                }

                link != null && current != null && connected != null && touchRemote -> {
                    TouchRemoteView(
                        peer = current.peer,
                        input = current.input,
                        cursor = link.remoteCursor,
                        mode = touchMode,
                        remoteIsTouch = remotePlatform == DevicePlatform.ANDROID,
                        remoteDisplayWidth = remoteDisplays?.let { it.displays.getOrNull(it.active)?.width },
                        viewport = viewport,
                        pointer = pointer,
                        onTouch = { pictureTouches += 1 },
                        modifier = Modifier.fillMaxSize(),
                    )
                    current.input?.let { RemoteKeyboard(it, keyboardRequests) }
                }

                link != null && current != null && connected != null -> {
                    RemoteVideoSurface(
                        peer = current.peer,
                        input = current.input,
                        cursor = link.remoteCursor,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                reconnecting != null -> {
                    // 旧连接已关掉、新连接还没建好：画面区域只显示重连提示，输入随之暂停。
                    CanvasMessage(stringResource(Res.string.remote_reconnecting, reconnecting.attempt.toString()))
                }

                else -> {
                    ConnectingView(safetyNumber)
                }
            }
        }
    }

    if (touchRemote) {
        Box(modifier = Modifier.fillMaxSize().background(GoRcColors.RemoteCanvas)) {
            picture(Modifier.fillMaxSize())
            TouchToolbar(
                status = status,
                controls = controls,
                input = current?.input,
                mode = touchMode,
                onModeChange = { touchMode = it },
                pointer = pointer,
                onShowKeyboard = { keyboardRequests += 1 },
                // 画面还没出来时没有黑边可放，也没有画面怕挡。
                picture = viewport.rect.takeIf { connected != null && captureProblem == null && viewport.video != IntSize.Zero },
                pictureTouches = pictureTouches,
                statsLine = statsLine(stats).takeIf { showStats },
            ) { modifier -> StatsOverlay(stats, remoteVideo, remoteStats, safetyNumber, modifier) }
            val toast = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 24.dp)
            if (leaving) {
                Text(
                    stringResource(Res.string.remote_back_again),
                    color = GoRcColors.OnHud,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = toast.background(GoRcColors.Hud, CircleShape).padding(horizontal = 18.dp, vertical = 10.dp),
                )
            } else {
                (obstacleNotice ?: audioNotice)?.let { PictureNotice(stringResource(it), toast.padding(horizontal = 16.dp)) }
            }
            if (session.showFiles && files != null) {
                FilesEffects(session)
                FilesPage(files, session.filesDevices(localName, localPlatform), hasSystemBack, onClose = session::closeFiles)
            }
        }
    } else {
        Column(modifier = Modifier.fillMaxSize().background(GoRcColors.RemoteCanvas)) {
            // 全屏时工具栏悬浮在画面上，出来与收回都不改变画面的大小：鼠标指着的东西不会挪位置。
            val host = fullscreen?.takeIf { inFullscreen }
            if (host !=
                null
            ) {
                FullscreenBar(host, status, controls)
            } else {
                SessionBar(status, controls, windowControlsWidth, showPeer = !inTab)
            }
            // 统计同样悬浮：打开、关掉都不能让画面忽大忽小。
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                picture(Modifier.fillMaxSize())
                if (showStats || obstacleNotice != null || audioNotice != null) {
                    overlay?.Show(
                        // 往下让开一点：对方窗口的关闭按钮常常就在画面的右上角。
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = STATS_TOP.dp, end = 14.dp, bottom = 14.dp),
                        fullscreen = inFullscreen,
                    ) {
                        // 浏览器一次只能在画面上留出一处，所以说明与统计放在一起。
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.End) {
                            obstacleNotice?.let { PictureNotice(stringResource(it)) }
                            audioNotice?.let { PictureNotice(stringResource(it)) }
                            if (showStats) StatsOverlay(stats, remoteVideo, remoteStats, safetyNumber)
                        }
                    }
                }
                clipboardCard?.let { card ->
                    overlay?.Show(modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp), fullscreen = inFullscreen) {
                        ClipboardCardView(card, onFetch = { clipboardFiles?.fetch() }, onCancel = { clipboardFiles?.cancel() })
                    }
                }
            }
        }
    }
}

/** 悬浮在画面上的一段说明。 */
@Composable
private fun PictureNotice(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text,
        color = GoRcColors.OnHud,
        style = MaterialTheme.typography.bodyMedium,
        modifier =
            modifier
                .widthIn(max = 380.dp)
                .background(GoRcColors.Hud, RoundedCornerShape(PictureOverlay.CORNER_RADIUS.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

/** 工具栏上显示的会话情况；[problem] 不为 null 时代替链路显示。 */
internal class SessionStatus(
    val peerName: String,
    val platform: DevicePlatform,
    val viewOnly: Boolean,
    val problem: String?,
    val path: ConnectionPath?,
    val roundTripMillis: Double?,
)

/** 工具栏的操作；两种版面共用。 */
internal class SessionControls(
    /** 被控端有多块显示器时才有。 */
    val displays: ControlMessage.DisplayList?,
    val onSelectDisplay: (Int) -> Unit,
    val qualityMode: QualityMode,
    val onQualityModeChange: (QualityMode) -> Unit,
    val showStats: Boolean,
    val onToggleStats: () -> Unit,
    /** 对方的隐私屏现在盖没盖着；对方没有打开这项设置（或不支持、只能查看）时为 null，不显示开关。 */
    val privacyOn: Boolean?,
    val onPrivacyChange: (Boolean) -> Unit,
    /** 能操控 Android 时用来发系统导航键，否则为 null。 */
    val androidInput: InputSender?,
    val onDisconnect: () -> Unit,
    val fullscreen: Boolean,
    /** 本机不能全屏时为 null，不显示按钮。 */
    val onToggleFullscreen: (() -> Unit)?,
    val showFiles: Boolean,
    /** 有文件正在传：按钮上带一个小点，窗口关着也看得出来。 */
    val transferring: Boolean,
    /** 对方没有授予，或有一边不支持时为 null，不显示按钮。 */
    val onOpenFiles: (() -> Unit)?,
    /** 对方授予了声音、也说明了情况时才有。 */
    val sound: SoundSwitch?,
    /** 对方采集得到；为 false 时喇叭变灰，仍然可以开关。 */
    val soundWorks: Boolean,
)

/** 放不放对方的声音（设置里的 `soundOn`）。 */
internal class SoundSwitch(
    val on: Boolean,
    val onChange: (Boolean) -> Unit,
)

/** 对方采集得到声音：正在放，或者只是我们没有要。 */
internal val AudioStateKind.audible: Boolean get() = this == AudioStateKind.PLAYING || this == AudioStateKind.OFF

/** 桌面全屏时悬浮在画面上边正中的工具栏，按 [EdgeReveal] 出现与收回。 */
@Composable
private fun FullscreenBar(
    fullscreen: FullscreenHost,
    status: SessionStatus,
    controls: SessionControls,
) {
    var visible by remember { mutableStateOf(true) }
    var width by remember { mutableIntStateOf(0) }
    LaunchedEffect(fullscreen) {
        val start = TimeSource.Monotonic.markNow()
        val reveal = EdgeReveal(FULLSCREEN_BAR_HEIGHT, now = 0)
        while (true) {
            delay(EDGE_POLL_MILLIS)
            visible = reveal.update(fullscreen.pointerFromTopCenter(), width, start.elapsedNow().inWholeMilliseconds)
        }
    }
    fullscreen.TopOverlay(visible) {
        // 与手机的工具栏、被控浮条一样固定用深底，在什么画面上都看得清。
        GoRcTheme(darkTheme = true) {
            val density = LocalDensity.current
            Row(
                modifier =
                    Modifier
                        .onSizeChanged {
                            width =
                                with(density) {
                                    it.width
                                        .toDp()
                                        .value
                                        .toInt()
                                }
                        }.background(GoRcColors.Hud, RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp))
                        .height(FULLSCREEN_BAR_HEIGHT.dp)
                        .padding(start = 18.dp, end = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusItems(status, nameWidth = 260.dp)
                // 屏幕窄时中间的控件可以横向滑动，退出全屏与“断开”始终看得见。
                Row(
                    modifier = Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) { SessionTools(controls, labelled = false) }
                FullscreenAction(controls)
                AppButton(
                    stringResource(Res.string.remote_disconnect),
                    controls.onDisconnect,
                    tone = ButtonTone.DANGER_SOLID,
                    height = 36.dp,
                )
            }
        }
    }
}

/** 桌面与浏览器的会话工具栏。窗口窄时中间的控件可以横向滑动，“断开”始终看得见。 */
@Composable
private fun SessionBar(
    status: SessionStatus,
    controls: SessionControls,
    windowControlsWidth: Dp,
    /** 设备名不在标签上时写在这里。 */
    showPeer: Boolean,
) {
    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        val roomy = maxWidth >= 900.dp
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    // 高度固定：状态文字换行时不能把工具栏撑高，画面会跟着变小。
                    .height(SESSION_BAR_HEIGHT.dp)
                    .padding(start = windowControlsWidth + 16.dp, end = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showPeer) DeviceTile(status.platform, status.peerName, lit = true, size = 32.dp)
            StatusItems(status, nameWidth = if (roomy) 260.dp else 140.dp, showName = showPeer)
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SessionTools(controls, labelled = roomy)
            }
            FullscreenAction(controls)
            AppButton(stringResource(Res.string.remote_disconnect), controls.onDisconnect, tone = ButtonTone.DANGER, height = 36.dp)
        }
    }
}

/** 对方名称、是不是只能查看、链路与延迟（或“正在重连”等情况）。 */
@Composable
private fun StatusItems(
    status: SessionStatus,
    nameWidth: Dp,
    showName: Boolean = true,
) {
    if (showName) {
        Text(
            status.peerName,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = nameWidth),
        )
    }
    if (status.viewOnly) Tag(stringResource(Res.string.remote_view_only_badge))
    if (status.problem != null) {
        HintText(status.problem)
    } else if (status.path != null) {
        PathLabel(status.path)
        status.roundTripMillis?.let { NumberText("${formatMillis(it)} ms", size = 13) }
    }
}

/** 工具栏中间的一排：系统导航、显示器、画质、隐私屏、统计。[labelled] 为地方够时多写上“显示器”几个字。 */
@Composable
private fun SessionTools(
    controls: SessionControls,
    labelled: Boolean,
) {
    controls.androidInput?.let { Row { AndroidNavigationButtons(it) } }
    controls.displays?.let { list ->
        if (labelled) HintText(stringResource(Res.string.remote_displays))
        Segmented(
            options = list.displays.map { "${it.index + 1}" },
            selected = list.displays.indexOfFirst { it.index == list.active },
            onSelect = { position ->
                val index = list.displays[position].index
                if (index != list.active) controls.onSelectDisplay(index)
            },
        )
    }
    Segmented(
        options = QualityMode.entries.map { stringResource(it.label) },
        selected = controls.qualityMode.ordinal,
        onSelect = { controls.onQualityModeChange(QualityMode.entries[it]) },
    )
    controls.privacyOn?.let { on ->
        IconAction(
            Res.drawable.ic_privacy,
            stringResource(if (on) Res.string.remote_privacy_off else Res.string.remote_privacy_on),
            { controls.onPrivacyChange(!on) },
            selected = on,
        )
    }
    controls.sound?.let { sound ->
        IconAction(
            if (sound.on) Res.drawable.ic_sound else Res.drawable.ic_mute,
            stringResource(if (sound.on) Res.string.remote_sound_off else Res.string.remote_sound_on),
            { sound.onChange(!sound.on) },
            tint =
                when {
                    !controls.soundWorks -> MaterialTheme.colorScheme.outline
                    sound.on -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.error
                },
        )
    }
    controls.onOpenFiles?.let { open ->
        Box {
            IconAction(Res.drawable.ic_folder, stringResource(Res.string.files_title), open, selected = controls.showFiles)
            if (controls.transferring) TransferDot(Modifier.align(Alignment.BottomEnd))
        }
    }
    IconAction(
        Res.drawable.ic_stats,
        stringResource(Res.string.remote_stats),
        controls.onToggleStats,
        selected = controls.showStats,
    )
}

/** 文件按钮角上的小点：正在传。 */
@Composable
internal fun TransferDot(modifier: Modifier) {
    Box(modifier.padding(4.dp).size(8.dp).background(AccentGradient, CircleShape))
}

/** 同一个按钮进出全屏，只换样式。 */
@Composable
private fun FullscreenAction(controls: SessionControls) {
    controls.onToggleFullscreen?.let { toggle ->
        IconAction(
            if (controls.fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen,
            stringResource(if (controls.fullscreen) Res.string.remote_fullscreen_exit else Res.string.remote_fullscreen),
            toggle,
            selected = controls.fullscreen,
        )
    }
}

@Composable
private fun CanvasMessage(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 640.dp),
        )
    }
}

/** 媒体连接迟迟没建好时的会话页：接着首页漫过来的渐变，显示安全码，可以和对方核对。 */
@Composable
private fun ConnectingView(safetyNumber: String) {
    Box(
        modifier = Modifier.fillMaxSize().heroGradient(HeroGradient.CARD, RectangleShape).padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            // 渐变铺满整页时亮部会伸到中间，垫一块压暗的底，白字才看得清。
            modifier = Modifier.background(ConnectingPanel, RoundedCornerShape(28.dp)).padding(horizontal = 32.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LineIcon(Res.drawable.ic_shield, contentDescription = null, size = 44.dp, tint = Color.White)
            Text(
                stringResource(Res.string.remote_secure_established),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HintText(stringResource(Res.string.safety_number_label), Modifier.padding(top = 2.dp), color = Color.White)
                SafetyDigits(safetyNumber, groupsPerRow = 3, color = Color.White)
            }
            Text(stringResource(Res.string.remote_link_connecting), color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** 桌面工具栏的高度（dp）；全屏时悬浮着，压得扁一些，少挡一点画面。 */
private const val SESSION_BAR_HEIGHT = 56
private const val FULLSCREEN_BAR_HEIGHT = 50
private const val STATS_TOP = 62

/** 全屏时隔多久看一次鼠标在不在屏幕上边。 */
private const val EDGE_POLL_MILLIS = 80L

/** 按过一次返回后，这段时间内再按一次才断开。 */
private const val LEAVE_CONFIRM_MILLIS = 2_500L

/** 说明键鼠为什么不起作用的文字显示这么久，够看完两遍。 */
private const val OBSTACLE_NOTICE_MILLIS = 15_000L

/** 没有传输实现时的固定状态。 */
private val NoLink: StateFlow<LinkState> = MutableStateFlow(LinkState.Connecting)

private val NoVideo: StateFlow<ControlMessage.VideoState?> = MutableStateFlow(null)
private val NoStreamStats: StateFlow<ControlMessage.StreamStats?> = MutableStateFlow(null)
private val NoFiles: StateFlow<Boolean> = MutableStateFlow(false)
private val NoClipboardCard: StateFlow<ClipboardCard?> = MutableStateFlow(null)
private val NoAudio: StateFlow<AudioStateKind?> = MutableStateFlow(null)
private val NoObstacle: StateFlow<InputObstacle> = MutableStateFlow(InputObstacle.NONE)

private val NoDisplays: StateFlow<ControlMessage.DisplayList?> = MutableStateFlow(null)

private val NoPrivacy: StateFlow<ControlMessage.PrivacyState?> = MutableStateFlow(null)

private val NoCapture: StateFlow<CaptureStateKind?> = MutableStateFlow(null)

private val ConnectingPanel = Color(0x33061246)

private const val FIRST_FRAME_POLL_MILLIS = 250L
