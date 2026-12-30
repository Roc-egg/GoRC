package com.go.rc.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.BuildInfo
import com.go.rc.core.model.DevicePlatform
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.settings.SwitchRow
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.update.AvailableUpdate
import com.go.rc.update.UpdateAction
import com.go.rc.update.UpdateFailure
import com.go.rc.update.UpdateState
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.common_cancel
import gorc.shared.generated.resources.settings_update_auto
import gorc.shared.generated.resources.settings_update_auto_hint
import gorc.shared.generated.resources.settings_update_check
import gorc.shared.generated.resources.settings_update_check_failed
import gorc.shared.generated.resources.settings_update_checking
import gorc.shared.generated.resources.settings_update_found
import gorc.shared.generated.resources.settings_update_latest
import gorc.shared.generated.resources.settings_update_show
import gorc.shared.generated.resources.update_controlled
import gorc.shared.generated.resources.update_controlled_approval
import gorc.shared.generated.resources.update_controlled_password
import gorc.shared.generated.resources.update_controlled_phone
import gorc.shared.generated.resources.update_controlling
import gorc.shared.generated.resources.update_current
import gorc.shared.generated.resources.update_download
import gorc.shared.generated.resources.update_downloading
import gorc.shared.generated.resources.update_failed_cancelled
import gorc.shared.generated.resources.update_failed_checksum
import gorc.shared.generated.resources.update_failed_download
import gorc.shared.generated.resources.update_failed_install
import gorc.shared.generated.resources.update_failed_permission
import gorc.shared.generated.resources.update_install
import gorc.shared.generated.resources.update_installing
import gorc.shared.generated.resources.update_later
import gorc.shared.generated.resources.update_mac_note
import gorc.shared.generated.resources.update_open_page
import gorc.shared.generated.resources.update_page_note
import gorc.shared.generated.resources.update_reload
import gorc.shared.generated.resources.update_retry
import gorc.shared.generated.resources.update_skip
import gorc.shared.generated.resources.update_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** “关于”里检查更新用到的状态与操作（ADR-037）。 */
internal class UpdateControls(
    val state: UpdateState,
    val onCheck: () -> Unit,
    /** 已经发现新版本时重新打开弹窗。 */
    val onShow: () -> Unit,
)

@Composable
internal fun UpdateOptions(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    updates: UpdateControls,
) {
    val found = updates.state.update
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppButton(
            stringResource(if (found != null) Res.string.settings_update_show else Res.string.settings_update_check),
            onClick = if (found != null) updates.onShow else updates.onCheck,
            tone = if (found != null) ButtonTone.ACCENT else ButtonTone.SOFT,
            height = 40.dp,
            enabled = updates.state != UpdateState.Checking,
        )
        val hint =
            when {
                found != null -> stringResource(Res.string.settings_update_found, found.version.toString())
                updates.state == UpdateState.Checking -> stringResource(Res.string.settings_update_checking)
                updates.state == UpdateState.UpToDate -> stringResource(Res.string.settings_update_latest)
                updates.state == UpdateState.CheckFailed -> stringResource(Res.string.settings_update_check_failed)
                else -> null
            }
        hint?.let { HintText(it) }
    }
    SwitchRow(
        title = stringResource(Res.string.settings_update_auto),
        hint = stringResource(Res.string.settings_update_auto_hint),
        checked = settings.autoCheckUpdate,
        onCheckedChange = { onChange(settings.copy(autoCheckUpdate = it)) },
    )
}

/** 正在进行、装更新会断开的会话（docs/01 §7.9）。 */
internal class UpdateInterrupts(
    /** 正在被控；[trusted] 为对方是信任的设备，重新连接不用密码。 */
    val controlled: Boolean,
    val trusted: Boolean,
    val requireApproval: Boolean,
    /** 正在控制别的设备，或与它们传文件。 */
    val controlling: Boolean,
)

/** 装之前要说清楚的：会断开谁，断开以后怎么连回来。去下载页自己装的不会断开。 */
internal fun updateNotes(
    platform: DevicePlatform,
    action: UpdateAction,
    interrupts: UpdateInterrupts,
): List<StringResource> =
    when (action) {
        UpdateAction.OPEN_PAGE -> {
            listOf(Res.string.update_page_note)
        }

        UpdateAction.RELOAD -> {
            emptyList()
        }

        UpdateAction.INSTALL -> {
            buildList {
                if (interrupts.controlled && platform == DevicePlatform.ANDROID) {
                    // 系统装好后不会替用户打开应用。
                    add(Res.string.update_controlled_phone)
                } else if (interrupts.controlled) {
                    add(Res.string.update_controlled)
                    if (!interrupts.trusted) add(Res.string.update_controlled_password)
                    if (interrupts.requireApproval) add(Res.string.update_controlled_approval)
                }
                if (interrupts.controlling) add(Res.string.update_controlling)
                if (platform == DevicePlatform.MACOS) add(Res.string.update_mac_note)
            }
        }
    }

internal val UpdateState.update: AvailableUpdate?
    get() =
        when (this) {
            is UpdateState.Available -> update
            is UpdateState.Downloading -> update
            is UpdateState.Installing -> update
            is UpdateState.Failed -> update
            UpdateState.Idle, UpdateState.Checking, UpdateState.UpToDate, UpdateState.CheckFailed -> null
        }

/**
 * 发现新版本的弹窗（docs/01 §7.9）：能装的平台下载并安装，网页版刷新，其余打开下载页。下载时可以取消，下次接着下。
 */
@Composable
internal fun UpdateDialog(
    state: UpdateState,
    platform: DevicePlatform,
    /** 安装会断开的会话。 */
    interrupts: UpdateInterrupts,
    onStart: () -> Unit,
    onOpenPage: (String) -> Unit,
    onCancelDownload: () -> Unit,
    onSkip: (AvailableUpdate) -> Unit,
    onDismiss: () -> Unit,
) {
    val update = state.update ?: return
    val busy = state is UpdateState.Downloading || state is UpdateState.Installing
    // 下载、安装时点外面不关闭，免得以为已经取消了。
    AppDialog(onDismiss = onDismiss.takeIf { !busy }) { _, maxHeight ->
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(Res.string.update_title, update.version.toString()), style = MaterialTheme.typography.titleMedium)
                HintText(stringResource(Res.string.update_current, BuildInfo.VERSION_NAME))
            }
            update.notes?.let { notes ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = (maxHeight - 300.dp).coerceIn(96.dp, 280.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                ) { Text(notes, style = MaterialTheme.typography.bodyMedium) }
            }
            when (state) {
                is UpdateState.Downloading -> {
                    DownloadProgress(state.progress)
                }

                is UpdateState.Installing -> {
                    HintText(stringResource(Res.string.update_installing))
                }

                is UpdateState.Failed -> {
                    HintText(stringResource(state.reason.message), color = MaterialTheme.colorScheme.error)
                }

                else -> {
                    updateNotes(platform, update.action, interrupts).forEach { HintText(stringResource(it)) }
                }
            }
            when {
                state is UpdateState.Downloading -> {
                    AppButton(stringResource(Res.string.common_cancel), onCancelDownload, Modifier.fillMaxWidth(), tone = ButtonTone.SOFT)
                }

                state is UpdateState.Installing -> {}

                else -> {
                    UpdateButtons(state, update, onStart, onOpenPage, onDismiss)
                    TextAction(
                        stringResource(Res.string.update_skip),
                        onClick = { onSkip(update) },
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateButtons(
    state: UpdateState,
    update: AvailableUpdate,
    onStart: () -> Unit,
    onOpenPage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val failed = state is UpdateState.Failed
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // 应用内装不上时，总还能自己去下载。
        val openPage = failed && update.action == UpdateAction.INSTALL
        AppButton(
            stringResource(if (openPage) Res.string.update_open_page else Res.string.update_later),
            onClick = { if (openPage) onOpenPage(update.pageUrl) else onDismiss() },
            modifier = Modifier.weight(1f),
            tone = ButtonTone.SOFT,
        )
        val label =
            when {
                failed -> Res.string.update_retry
                update.action == UpdateAction.INSTALL -> Res.string.update_install
                update.action == UpdateAction.RELOAD -> Res.string.update_reload
                else -> Res.string.update_download
            }
        AppButton(
            stringResource(label),
            onClick = { if (update.action == UpdateAction.OPEN_PAGE) onOpenPage(update.pageUrl) else onStart() },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DownloadProgress(progress: Float?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            HintText(stringResource(Res.string.update_downloading))
            progress?.let { NumberText("${(it * 100).roundToInt()}%", size = 13) }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(
                Modifier
                    .fillMaxWidth((progress ?: 0f).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(AccentGradient),
            )
        }
    }
}

private val UpdateFailure.message
    get() =
        when (this) {
            UpdateFailure.DOWNLOAD -> Res.string.update_failed_download
            UpdateFailure.CHECKSUM -> Res.string.update_failed_checksum
            UpdateFailure.PERMISSION -> Res.string.update_failed_permission
            UpdateFailure.CANCELLED -> Res.string.update_failed_cancelled
            UpdateFailure.INSTALL -> Res.string.update_failed_install
        }
