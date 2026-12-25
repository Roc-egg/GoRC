package com.go.rc.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.QualityMode
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.quality_auto
import gorc.shared.generated.resources.quality_auto_hint
import gorc.shared.generated.resources.quality_original
import gorc.shared.generated.resources.quality_original_hint
import gorc.shared.generated.resources.quality_smooth
import gorc.shared.generated.resources.quality_smooth_hint
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 带标题的卡片分组（设置页）。 */
@Composable
internal fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 6.dp, bottom = 8.dp))
        Box(modifier = Modifier.fillMaxWidth().card(RoundedCornerShape(22.dp)).padding(18.dp)) {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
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

/** 档位的一句话说明（docs/01 §6.1）。 */
internal val QualityMode.hint: StringResource
    get() =
        when (this) {
            QualityMode.AUTO -> Res.string.quality_auto_hint
            QualityMode.SMOOTH -> Res.string.quality_smooth_hint
            QualityMode.ORIGINAL -> Res.string.quality_original_hint
        }
