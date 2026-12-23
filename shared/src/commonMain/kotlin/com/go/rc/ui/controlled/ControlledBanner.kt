package com.go.rc.ui.controlled

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.controlled.ControlledHost
import com.go.rc.core.session.link.CaptureStatus
import com.go.rc.core.session.link.InputStatus
import com.go.rc.core.session.link.LinkState
import com.go.rc.core.session.link.PeerLink
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.controlled_banner
import gorc.shared.generated.resources.controlled_capture_again
import gorc.shared.generated.resources.controlled_capture_consent
import gorc.shared.generated.resources.controlled_capture_failed
import gorc.shared.generated.resources.controlled_capture_permission
import gorc.shared.generated.resources.controlled_capture_unsupported
import gorc.shared.generated.resources.controlled_disconnect
import gorc.shared.generated.resources.controlled_input_permission
import gorc.shared.generated.resources.controlled_input_service
import gorc.shared.generated.resources.controlled_input_unsupported
import gorc.shared.generated.resources.controlled_permission_dev_launch
import gorc.shared.generated.resources.controlled_permission_stale
import gorc.shared.generated.resources.controlled_reconnecting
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
 * [host] 不为 null（Android）时授权方式不同：共享屏幕要在系统弹窗里允许，操控要开启无障碍服务，提示条带上相应的按钮。
 * 应用窗口之外的浮条由宿主显示（[com.go.rc.controlled.ControlledIndicator]），这里只管应用里的。
 */
@Composable
internal fun ControlledBanner(
    peerName: String,
    link: PeerLink?,
    developmentLaunch: Boolean,
    onDisconnect: () -> Unit,
    host: ControlledHost? = null,
) {
    val capture by (link?.capture ?: NoCapture).collectAsState()
    val captureProblem =
        when (capture) {
            CaptureStatus.PERMISSION_REQUIRED -> {
                if (host !=
                    null
                ) {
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
    val reconnecting = if (linkState is LinkState.Reconnecting) Res.string.controlled_reconnecting else null
    val input by (link?.inputStatus ?: NoInput).collectAsState()
    val inputProblem =
        when (input) {
            InputStatus.PERMISSION_REQUIRED -> {
                if (host !=
                    null
                ) {
                    Res.string.controlled_input_service
                } else {
                    Res.string.controlled_input_permission
                }
            }

            InputStatus.UNSUPPORTED -> {
                Res.string.controlled_input_unsupported
            }

            InputStatus.NOT_GRANTED, InputStatus.READY -> {
                null
            }
        }
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                // 只避开顶部与两侧的系统栏：提示条在页面最上方，底部由导航栏自己处理。
                modifier =
                    Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(Res.string.controlled_banner, peerName),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDisconnect) { Text(stringResource(Res.string.controlled_disconnect)) }
            }
            val permissionMissing = capture == CaptureStatus.PERMISSION_REQUIRED || input == InputStatus.PERMISSION_REQUIRED
            val permissionHint =
                when {
                    !permissionMissing || host != null -> null
                    developmentLaunch -> Res.string.controlled_permission_dev_launch
                    else -> Res.string.controlled_permission_stale
                }
            listOfNotNull(reconnecting, captureProblem, inputProblem, permissionHint).forEach { problem ->
                Text(
                    stringResource(problem),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                )
            }
            if (host != null && permissionMissing) {
                Row(modifier = Modifier.padding(horizontal = 8.dp)) {
                    if (capture == CaptureStatus.PERMISSION_REQUIRED) {
                        TextButton(onClick = host::requestScreenCapture) { Text(stringResource(Res.string.controlled_capture_again)) }
                    }
                    if (input == InputStatus.PERMISSION_REQUIRED) {
                        TextButton(onClick = host::openInputSettings) { Text(stringResource(Res.string.home_input_enable)) }
                    }
                }
            }
        }
    }
}

private val NoCapture: StateFlow<CaptureStatus> = MutableStateFlow(CaptureStatus.NOT_STARTED)

private val NoInput: StateFlow<InputStatus> = MutableStateFlow(InputStatus.NOT_GRANTED)

private val NoLinkState: StateFlow<LinkState> = MutableStateFlow(LinkState.Connecting)
