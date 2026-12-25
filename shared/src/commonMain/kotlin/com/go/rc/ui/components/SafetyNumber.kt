package com.go.rc.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** 安全码（docs/03 §6.5）的数字：每行 [groupsPerRow] 组、上下对齐，方便两边逐组念出来核对。 */
@Composable
internal fun SafetyDigits(
    number: String,
    groupsPerRow: Int,
    modifier: Modifier = Modifier,
    size: Int = 16,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(modifier = modifier) {
        number.split(' ').chunked(groupsPerRow).forEach { row ->
            Row(
                horizontalArrangement = Arrangement.spacedBy((size * 0.75f).dp),
            ) { row.forEach { NumberText(it, size = size, color = color) } }
        }
    }
}
