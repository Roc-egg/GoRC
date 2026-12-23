package com.go.rc.ui.controlled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.go.rc.controlled.ControlledIndicator
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.controlled_banner
import gorc.shared.generated.resources.controlled_disconnect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.compose.resources.stringResource

/** 桌面的会话浮条（docs/01 §7.4）：会话状态由共享代码写入，窗口由 [ControlledFloatingBar] 显示。 */
class DesktopControlledIndicator : ControlledIndicator {
    private val mutablePeerName = MutableStateFlow<String?>(null)
    internal val peerName: StateFlow<String?> = mutablePeerName.asStateFlow()

    private val mutableDisconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val disconnectRequests: Flow<Unit> = mutableDisconnects.asSharedFlow()

    override fun onSessionChanged(peerName: String?) {
        mutablePeerName.value = peerName
    }

    internal fun requestDisconnect() {
        mutableDisconnects.tryEmit(Unit)
    }
}

/**
 * 被控期间置顶在屏幕上方的小窗口：对方名称与“断开”，可以拖开、不能关闭。信任的设备可以免确认连接（ADR-027），
 * 应用窗口最小化时它是唯一的提示。不抢键盘焦点：对方正在往别的窗口里打字。
 */
@Composable
fun ControlledFloatingBar(indicator: DesktopControlledIndicator) {
    val peerName by indicator.peerName.collectAsState()
    val name = peerName ?: return
    GoRcTheme {
        val title = stringResource(Res.string.controlled_banner, name)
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
            WindowDraggableArea {
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(24.dp)) {
                    Row(
                        modifier = Modifier.padding(start = 20.dp, end = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            title,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 360.dp),
                        )
                        TextButton(
                            onClick = indicator::requestDisconnect,
                            // 默认的主色在深红底上看不清。
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                        ) { Text(stringResource(Res.string.controlled_disconnect), fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}
