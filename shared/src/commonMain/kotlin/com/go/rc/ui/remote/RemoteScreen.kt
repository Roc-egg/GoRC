package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.go.rc.ConnectRequest
import com.go.rc.core.model.QualityMode
import com.go.rc.ui.components.QualityModeSelector
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.remote_connecting
import gorc.shared.generated.resources.remote_disconnect
import gorc.shared.generated.resources.remote_engine_pending
import gorc.shared.generated.resources.remote_view_only_badge
import org.jetbrains.compose.resources.stringResource

/**
 * 远程会话页（docs/01-product-design.md §8.2）：全屏远程画面，顶部悬浮工具栏可切换画质档位与断开。
 *
 * 画面由原生引擎渲染到平台视图（SurfaceView / CAMetalLayer / XComponent / 子窗口 / video 元素）后嵌入此处；
 * 引擎接入前显示连接占位。
 */
@Composable
fun RemoteScreen(
    request: ConnectRequest,
    qualityMode: QualityMode,
    onQualityModeChange: (QualityMode) -> Unit,
    onDisconnect: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize().background(GoRcColors.RemoteCanvas)) {
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator(color = Color.White)
            Text(stringResource(Res.string.remote_connecting, request.deviceIdText), color = Color.White)
            Text(stringResource(Res.string.remote_engine_pending), color = Color.White.copy(alpha = 0.6f))
        }

        Surface(
            modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(12.dp),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(request.deviceIdText, style = MaterialTheme.typography.titleSmall)
                if (request.viewOnly) {
                    Text(
                        stringResource(Res.string.remote_view_only_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                QualityModeSelector(selected = qualityMode, onSelect = onQualityModeChange)
                TextButton(onClick = onDisconnect) { Text(stringResource(Res.string.remote_disconnect)) }
            }
        }
    }
}
