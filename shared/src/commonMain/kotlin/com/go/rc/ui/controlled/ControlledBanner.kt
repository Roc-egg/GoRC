package com.go.rc.ui.controlled

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.go.rc.FilesHost
import com.go.rc.controlled.ControlledHost
import com.go.rc.controlled.ScreenShareHost
import com.go.rc.core.protocol.AudioStateKind
import com.go.rc.core.session.link.CaptureStatus
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.core.session.link.InputStatus
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.files.current
import com.go.rc.ui.files.peerTransferText
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.controlled_audio
import gorc.shared.generated.resources.controlled_banner
import gorc.shared.generated.resources.controlled_banner_files
import gorc.shared.generated.resources.controlled_capture_again
import gorc.shared.generated.resources.controlled_capture_consent
import gorc.shared.generated.resources.controlled_capture_failed
import gorc.shared.generated.resources.controlled_capture_permission
import gorc.shared.generated.resources.controlled_capture_unsupported
import gorc.shared.generated.resources.controlled_disconnect
import gorc.shared.generated.resources.controlled_files_access
import gorc.shared.generated.resources.controlled_input_consent
import gorc.shared.generated.resources.controlled_input_permission
import gorc.shared.generated.resources.controlled_input_service
import gorc.shared.generated.resources.controlled_input_unsupported
import gorc.shared.generated.resources.controlled_permission_dev_launch
import gorc.shared.generated.resources.controlled_permission_stale
import gorc.shared.generated.resources.controlled_photos_access
import gorc.shared.generated.resources.controlled_reconnecting
import gorc.shared.generated.resources.files_access_open
import gorc.shared.generated.resources.home_input_enable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource

/**
 * 被控提示条（docs/01 §8.4 会话浮条的简化版）：会话期间常驻应用顶部，显示对方名称与“断开”，不能关闭。
 * 屏幕采集没有开始（缺少“屏幕录制”权限、平台未实现、失败）时在下面一行说明，免得被控端以为对方能看到画面；
 * 授予了操控权限但本机还不能注入（缺少“辅助功能”权限、平台未实现）时同样说明。
 * 缺权限时再说明一句开关开着却不生效的原因：开发运行（[developmentLaunch]）时权限记在启动它的终端或 IDE 名下；否则多半是
 * macOS 的授权还绑在旧签名上（重新打包、升级之后），要移除再添加。
 * 授权方式不同的平台，提示条带上相应的按钮：[host] 不为 null（Android、鸿蒙、Linux 的 Wayland 会话）时共享屏幕要在系统弹窗里允许；
 * [inputHost] 不为 null（Android）时操控要开启无障碍服务。
 * 应用窗口之外的浮条由宿主显示（[com.go.rc.controlled.ControlledIndicator]），这里只管应用里的。
 */
@Composable
internal fun ControlledBanner(
    peerName: String,
    link: PeerLink?,
    developmentLaunch: Boolean,
    onDisconnect: () -> Unit,
    /** 对方只传文件，看不到屏幕（ADR-042）。 */
    filesOnly: Boolean = false,
    host: ScreenShareHost? = null,
    inputHost: ControlledHost? = null,
    filesHost: FilesHost? = null,
    /** 左上角被系统窗口按钮占用的宽度（macOS，见 AppEnvironment.windowControlsWidth）。 */
    startInset: Dp = 0.dp,
) {
    val capture by (link?.capture ?: NoCapture).collectAsState()
    val captureProblem =
        when (capture) {
            CaptureStatus.PERMISSION_REQUIRED -> {
                if (host != null) {
                    Res.string.controlled_capture_consent
                } else {
                    Res.string.controlled_capture_permission
                }
            }

            CaptureStatus.UNSUPPORTED -> {
                Res.string.controlled_capture_unsupported
            }

            CaptureStatus.FAILED -> {
                Res.string.controlled_capture_failed
            }

            CaptureStatus.NOT_STARTED, CaptureStatus.STREAMING -> {
                null
            }
        }
    val linkState by (link?.state ?: NoLinkState).collectAsState()
    val transfers by (link?.files?.transfers ?: NoTransfers).collectAsState()
    val audio by (link?.sharingAudio ?: NoAudio).collectAsState()
    val reconnecting = if (linkState is LinkState.Reconnecting) Res.string.controlled_reconnecting else null
    val input by (link?.inputStatus ?: NoInput).collectAsState()
    val inputProblem =
        when (input) {
            InputStatus.PERMISSION_REQUIRED -> {
                when {
                    inputHost != null -> Res.string.controlled_input_service

                    // Linux 的 Wayland 会话：共享屏幕与操作在同一个系统弹窗里允许，还没有允许共享时只提示前者。
                    host != null -> Res.string.controlled_input_consent.takeIf { capture != CaptureStatus.PERMISSION_REQUIRED }

                    else -> Res.string.controlled_input_permission
                }
            }

            InputStatus.UNSUPPORTED -> {
                Res.string.controlled_input_unsupported
            }

            InputStatus.NOT_GRANTED, InputStatus.READY -> {
                null
            }
        }
    Column(
        // 只避开顶部与两侧的系统栏：提示条在页面最上方，底部由导航栏自己处理。
        modifier =
            Modifier
                .fillMaxWidth()
                // 只传文件时没有共享屏幕替它撑着，锁屏后应用很快会被系统暂停。
                .then(if (filesOnly || transfers.current() != null) Modifier.keepScreenOn() else Modifier)
                .background(MaterialTheme.colorScheme.errorContainer)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = startInset + 16.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val color = MaterialTheme.colorScheme.onErrorContainer
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(8.dp).background(color, CircleShape))
            Text(
                stringResource(if (filesOnly) Res.string.controlled_banner_files else Res.string.controlled_banner, peerName),
                color = color,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            AppButton(stringResource(Res.string.controlled_disconnect), onDisconnect, tone = ButtonTone.DANGER_SOLID, height = 34.dp)
        }
        val permissionMissing = capture == CaptureStatus.PERMISSION_REQUIRED || input == InputStatus.PERMISSION_REQUIRED
        val permissionHint =
            when {
                !permissionMissing || host != null -> null
                developmentLaunch -> Res.string.controlled_permission_dev_launch
                else -> Res.string.controlled_permission_stale
            }
        if (audio == AudioStateKind.PLAYING) HintText(stringResource(Res.string.controlled_audio), color = color)
        transfers.current()?.let { HintText(peerTransferText(it), color = color) }
        listOfNotNull(reconnecting, captureProblem, inputProblem, permissionHint).forEach { problem ->
            HintText(stringResource(problem), color = color)
        }
        // 对方能传文件，但系统还不让 GoRC 读写（Android、鸿蒙要用户另外允许）。
        val filesGranted by (filesHost?.granted ?: AlwaysGranted).collectAsState()
        if (filesHost != null && link?.files != null && !filesGranted) {
            HintText(stringResource(Res.string.controlled_files_access), color = color)
            AppButton(stringResource(Res.string.files_access_open), filesHost::requestAccess, tone = ButtonTone.SURFACE, height = 36.dp)
        }
        val photosBlocked by (filesHost?.photosBlocked ?: NotBlocked).collectAsState()
        if (filesHost != null && link?.files != null && photosBlocked) {
            HintText(stringResource(Res.string.controlled_photos_access), color = color)
            AppButton(stringResource(Res.string.files_access_open), filesHost::requestPhotos, tone = ButtonTone.SURFACE, height = 36.dp)
        }
        if (host != null && permissionMissing) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (capture == CaptureStatus.PERMISSION_REQUIRED) {
                    AppButton(
                        stringResource(Res.string.controlled_capture_again),
                        host::requestScreenCapture,
                        tone = ButtonTone.SURFACE,
                        height = 36.dp,
                    )
                }
                if (inputHost != null && input == InputStatus.PERMISSION_REQUIRED) {
                    AppButton(
                        stringResource(Res.string.home_input_enable),
                        inputHost::openInputSettings,
                        tone = ButtonTone.SURFACE,
                        height = 36.dp,
                    )
                }
            }
        }
    }
}

private val NoCapture: StateFlow<CaptureStatus> = MutableStateFlow(CaptureStatus.NOT_STARTED)

private val NoInput: StateFlow<InputStatus> = MutableStateFlow(InputStatus.NOT_GRANTED)

private val AlwaysGranted: StateFlow<Boolean> = MutableStateFlow(true)

private val NotBlocked: StateFlow<Boolean> = MutableStateFlow(false)

private val NoTransfers: StateFlow<List<FileTransfer>> = MutableStateFlow(emptyList())
private val NoAudio: StateFlow<AudioStateKind?> = MutableStateFlow(null)

private val NoLinkState: StateFlow<LinkState> = MutableStateFlow(LinkState.Connecting)
