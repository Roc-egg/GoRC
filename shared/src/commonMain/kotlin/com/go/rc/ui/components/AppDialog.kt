package com.go.rc.ui.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * 对话框外壳：大圆角、按窗口宽度收窄。[onDismiss] 为 null 时点外面、按返回键都不关闭，必须在里面明确选择。
 * [content] 收到对话框的宽度与最多能占的高度，用来调整排版。
 */
@Composable
internal fun AppDialog(
    onDismiss: (() -> Unit)?,
    maxWidth: Dp = 440.dp,
    content: @Composable ColumnScope.(width: Dp, maxHeight: Dp) -> Unit,
) {
    Dialog(
        onDismissRequest = { onDismiss?.invoke() },
        properties =
            DialogProperties(
                dismissOnBackPress = onDismiss != null,
                dismissOnClickOutside = onDismiss != null,
                // 系统默认的对话框宽度在手机上偏窄，权限与提醒会挤成很多行。
                usePlatformDefaultWidth = false,
            ),
    ) {
        BoxWithConstraints(modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp).widthIn(max = maxWidth)) {
            val width = this.maxWidth
            val height = this.maxHeight
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surface,
            ) { Column { content(width, height) } }
        }
    }
}
