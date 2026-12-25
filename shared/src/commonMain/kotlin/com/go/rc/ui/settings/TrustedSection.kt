package com.go.rc.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.data.TrustedController
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.SectionCard
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.components.formatLocalTime
import com.go.rc.ui.components.label
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.settings_recent_controllers_blocked
import gorc.shared.generated.resources.settings_recent_controllers_hint
import gorc.shared.generated.resources.settings_recent_controllers_title
import gorc.shared.generated.resources.settings_trust
import gorc.shared.generated.resources.settings_trusted_empty
import gorc.shared.generated.resources.settings_trusted_empty_unattended
import gorc.shared.generated.resources.settings_trusted_hint
import gorc.shared.generated.resources.settings_trusted_last
import gorc.shared.generated.resources.settings_trusted_revoke
import gorc.shared.generated.resources.settings_trusted_title
import org.jetbrains.compose.resources.stringResource

/**
 * “信任的设备”分组（docs/01 §7.3、§8.5）：可以免密连接本机的名单，以及最近控制过本机、可以加进来的设备。
 * [canTrust] 为 false 表示正在被控，不能添加——对方的键鼠也点得到这里。
 */
@Composable
internal fun TrustedSection(
    trustedControllers: List<TrustedController>,
    onRevoke: (TrustedController) -> Unit,
    recentControllers: List<TrustedController>,
    canTrust: Boolean,
    onTrust: (TrustedController) -> Unit,
    /** “被控时需要我确认”开着时，信任是在确认窗口里勾选的；关闭后要在这里选（ADR-029）。 */
    asksForApproval: Boolean,
) {
    SectionCard(title = stringResource(Res.string.settings_trusted_title)) {
        if (trustedControllers.isEmpty()) {
            val hint = if (asksForApproval) Res.string.settings_trusted_empty else Res.string.settings_trusted_empty_unattended
            HintText(stringResource(hint))
        } else {
            HintText(stringResource(Res.string.settings_trusted_hint))
        }
        trustedControllers.forEach { controller ->
            ControllerRow(controller) { TextAction(stringResource(Res.string.settings_trusted_revoke), onClick = { onRevoke(controller) }) }
        }
        if (recentControllers.isNotEmpty()) {
            Text(stringResource(Res.string.settings_recent_controllers_title), style = MaterialTheme.typography.labelLarge)
            HintText(
                stringResource(
                    if (canTrust) Res.string.settings_recent_controllers_hint else Res.string.settings_recent_controllers_blocked,
                ),
            )
            recentControllers.forEach { controller ->
                ControllerRow(controller) {
                    TextAction(stringResource(Res.string.settings_trust), enabled = canTrust, onClick = { onTrust(controller) })
                }
            }
        }
    }
}

/** 一台控制过本机的设备：名称、平台与上次连接的时间，右侧是操作。 */
@Composable
private fun ControllerRow(
    controller: TrustedController,
    action: @Composable () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(controller.name, style = MaterialTheme.typography.bodyLarge)
            val platform = stringResource(controller.platform.label)
            HintText(stringResource(Res.string.settings_trusted_last, platform, formatLocalTime(controller.lastConnectedAtMillis)))
        }
        action()
    }
}
