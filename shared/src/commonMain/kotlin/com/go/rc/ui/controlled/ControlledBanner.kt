package com.go.rc.ui.controlled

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.controlled_banner
import gorc.shared.generated.resources.controlled_disconnect
import org.jetbrains.compose.resources.stringResource

/**
 * 被控提示条（docs/01 §8.4 会话浮条的简化版）：会话期间常驻应用顶部，显示对方名称与“断开”，不能关闭。
 * 系统级置顶浮条随各平台被控实现（B7）补上。
 */
@Composable
internal fun ControlledBanner(
    peerName: String,
    onDisconnect: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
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
    }
}
