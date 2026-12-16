package com.go.rc.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.QualityMode
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.quality_auto
import gorc.shared.generated.resources.quality_original
import gorc.shared.generated.resources.quality_smooth
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 带标题的卡片分组。 */
@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** 画质档位的界面文案。 */
val QualityMode.label: StringResource
    get() =
        when (this) {
            QualityMode.AUTO -> Res.string.quality_auto
            QualityMode.SMOOTH -> Res.string.quality_smooth
            QualityMode.ORIGINAL -> Res.string.quality_original
        }

/** 自动 / 流畅 / 原画 三段选择器；设置页和远程会话工具栏共用。 */
@Composable
fun QualityModeSelector(
    selected: QualityMode,
    onSelect: (QualityMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    SingleChoiceSegmentedButtonRow(modifier = modifier) {
        QualityMode.entries.forEachIndexed { index, mode ->
            SegmentedButton(
                selected = mode == selected,
                onClick = { onSelect(mode) },
                shape = SegmentedButtonDefaults.itemShape(index, QualityMode.entries.size),
            ) {
                Text(stringResource(mode.label))
            }
        }
    }
}
