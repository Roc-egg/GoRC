package com.go.rc.ui.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.protocol.file.DeleteKind
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_cancel
import gorc.shared.generated.resources.files_delete
import gorc.shared.generated.resources.files_delete_failed
import gorc.shared.generated.resources.files_delete_forever
import gorc.shared.generated.resources.files_delete_many
import gorc.shared.generated.resources.files_delete_one
import gorc.shared.generated.resources.files_delete_recycle
import gorc.shared.generated.resources.files_delete_trash
import gorc.shared.generated.resources.files_deleting
import org.jetbrains.compose.resources.stringResource

/** 删之前问一句：几项、在哪台设备上、找不找得回来（docs/01 §8.2）。[device] 为那台设备的名字。 */
@Composable
internal fun DeleteDialog(
    state: FilePaneState,
    device: String,
    platform: DevicePlatform,
) {
    val deletion = state.deletion ?: return
    AppDialog(onDismiss = if (deletion.running) null else state::dismissDeletion, maxWidth = 400.dp) { _, _ ->
        Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val title =
                if (deletion.names.size == 1) {
                    stringResource(Res.string.files_delete_one, visibleName(deletion.names.single()))
                } else {
                    stringResource(Res.string.files_delete_many, "${deletion.names.size}")
                }
            Text(title, style = MaterialTheme.typography.titleMedium)
            val where =
                when {
                    deletion.kind == DeleteKind.FOREVER -> Res.string.files_delete_forever
                    platform == DevicePlatform.WINDOWS -> Res.string.files_delete_recycle
                    else -> Res.string.files_delete_trash
                }
            val forever = deletion.kind == DeleteKind.FOREVER
            HintText(
                stringResource(where, device),
                color = if (forever) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            deletion.problem?.let {
                HintText(stringResource(Res.string.files_delete_failed, stringResource(it.label)), color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(
                    stringResource(Res.string.files_cancel),
                    state::dismissDeletion,
                    Modifier.weight(1f),
                    tone = ButtonTone.SOFT,
                    enabled = !deletion.running,
                )
                AppButton(
                    stringResource(if (deletion.running) Res.string.files_deleting else Res.string.files_delete),
                    state::confirmDeletion,
                    Modifier.weight(1f),
                    tone = ButtonTone.DANGER_SOLID,
                    enabled = !deletion.running,
                )
            }
        }
    }
}
