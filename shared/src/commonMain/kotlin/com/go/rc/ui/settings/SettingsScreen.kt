package com.go.rc.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.BuildInfo
import com.go.rc.EngineStatus
import com.go.rc.SelfTestResult
import com.go.rc.core.model.CodecPreference
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.data.TrustedController
import com.go.rc.ui.components.QualityModeSelector
import com.go.rc.ui.components.SectionCard
import com.go.rc.ui.components.formatLocalTime
import com.go.rc.ui.components.label
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.settings_about_title
import gorc.shared.generated.resources.settings_codec
import gorc.shared.generated.resources.settings_codec_auto
import gorc.shared.generated.resources.settings_engine_unavailable
import gorc.shared.generated.resources.settings_engine_version
import gorc.shared.generated.resources.settings_force_relay
import gorc.shared.generated.resources.settings_force_relay_hint
import gorc.shared.generated.resources.settings_fps_follow
import gorc.shared.generated.resources.settings_lan_direct
import gorc.shared.generated.resources.settings_lan_direct_hint
import gorc.shared.generated.resources.settings_lan_only
import gorc.shared.generated.resources.settings_lan_only_hint
import gorc.shared.generated.resources.settings_license
import gorc.shared.generated.resources.settings_max_fps
import gorc.shared.generated.resources.settings_network_title
import gorc.shared.generated.resources.settings_quality_mode
import gorc.shared.generated.resources.settings_quality_mode_hint
import gorc.shared.generated.resources.settings_quality_title
import gorc.shared.generated.resources.settings_relay_credential
import gorc.shared.generated.resources.settings_relay_server
import gorc.shared.generated.resources.settings_relay_server_hint
import gorc.shared.generated.resources.settings_relay_server_hint_own
import gorc.shared.generated.resources.settings_relay_username
import gorc.shared.generated.resources.settings_require_approval
import gorc.shared.generated.resources.settings_require_approval_hint
import gorc.shared.generated.resources.settings_require_approval_hint_screen
import gorc.shared.generated.resources.settings_security_title
import gorc.shared.generated.resources.settings_selftest_action
import gorc.shared.generated.resources.settings_selftest_failed
import gorc.shared.generated.resources.settings_selftest_hint
import gorc.shared.generated.resources.settings_selftest_passed
import gorc.shared.generated.resources.settings_selftest_running
import gorc.shared.generated.resources.settings_signal_server
import gorc.shared.generated.resources.settings_signal_server_hint
import gorc.shared.generated.resources.settings_signal_server_hint_required
import gorc.shared.generated.resources.settings_trusted_add_needs_approval
import gorc.shared.generated.resources.settings_trusted_empty
import gorc.shared.generated.resources.settings_trusted_last
import gorc.shared.generated.resources.settings_trusted_revoke
import gorc.shared.generated.resources.settings_trusted_title
import gorc.shared.generated.resources.settings_version
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * 设置页（docs/01-product-design.md §8.5）。[trustedControllers] 为可以免密连接本机的设备，本机不能被控时为 null，不显示“安全”分组。
 * [systemAsksForScreen]：系统每次都会另外弹窗询问是否共享屏幕（Android），在开关下说明，免得以为关掉确认就什么都不用点。
 */
@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    engine: EngineStatus,
    onRunSelfTest: suspend () -> SelfTestResult,
    onChange: (AppSettings) -> Unit,
    trustedControllers: List<TrustedController>?,
    onRevokeController: (TrustedController) -> Unit,
    systemAsksForScreen: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 840.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        QualitySection(settings, onChange)
        NetworkSection(settings, onChange)
        if (trustedControllers != null) {
            SecuritySection(settings, onChange, trustedControllers, onRevokeController, systemAsksForScreen)
        }
        SectionCard(title = stringResource(Res.string.settings_about_title)) {
            Text(stringResource(Res.string.settings_version, BuildInfo.VERSION_NAME))
            when (engine) {
                is EngineStatus.Loaded -> {
                    Text(stringResource(Res.string.settings_engine_version, engine.version))
                    SelfTestRow(onRunSelfTest)
                }

                EngineStatus.Unavailable -> {
                    Text(stringResource(Res.string.settings_engine_unavailable), color = MaterialTheme.colorScheme.error)
                }

                EngineStatus.NotApplicable -> {
                    // 浏览器没有原生引擎，不显示这一行。
                }
            }
            Text(stringResource(Res.string.settings_license), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SecuritySection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    trustedControllers: List<TrustedController>,
    onRevoke: (TrustedController) -> Unit,
    systemAsksForScreen: Boolean,
) {
    SectionCard(title = stringResource(Res.string.settings_security_title)) {
        SwitchRow(
            title = stringResource(Res.string.settings_require_approval),
            hint = stringResource(Res.string.settings_require_approval_hint),
            checked = settings.requireApproval,
            onCheckedChange = { onChange(settings.copy(requireApproval = it)) },
        )
        if (systemAsksForScreen) Hint(stringResource(Res.string.settings_require_approval_hint_screen))
        Text(stringResource(Res.string.settings_trusted_title), style = MaterialTheme.typography.labelLarge)
        // 信任只能在确认窗口里建立，关闭确认后没有这个窗口，要说明怎么添加（docs/01 §7.3）。
        if (!settings.requireApproval) {
            Hint(stringResource(Res.string.settings_trusted_add_needs_approval))
        } else if (trustedControllers.isEmpty()) {
            Hint(stringResource(Res.string.settings_trusted_empty))
        }
        trustedControllers.forEach { controller ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(controller.name, style = MaterialTheme.typography.bodyLarge)
                    val platform = stringResource(controller.platform.label)
                    Hint(stringResource(Res.string.settings_trusted_last, platform, formatLocalTime(controller.lastConnectedAtMillis)))
                }
                TextButton(onClick = { onRevoke(controller) }) { Text(stringResource(Res.string.settings_trusted_revoke)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QualitySection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
) {
    SectionCard(title = stringResource(Res.string.settings_quality_title)) {
        Text(stringResource(Res.string.settings_quality_mode), style = MaterialTheme.typography.labelLarge)
        QualityModeSelector(selected = settings.qualityMode, onSelect = { onChange(settings.copy(qualityMode = it)) })
        Hint(stringResource(Res.string.settings_quality_mode_hint))

        Text(stringResource(Res.string.settings_max_fps), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FrameRateLimit.OPTIONS.forEach { fps ->
                FilterChip(
                    selected = settings.maxFps == fps,
                    onClick = { onChange(settings.copy(maxFps = fps)) },
                    label = {
                        Text(if (fps == FrameRateLimit.FOLLOW_DISPLAY) stringResource(Res.string.settings_fps_follow) else "$fps")
                    },
                )
            }
        }

        Text(stringResource(Res.string.settings_codec), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow {
            CodecPreference.entries.forEachIndexed { index, preference ->
                SegmentedButton(
                    selected = settings.codecPreference == preference,
                    onClick = { onChange(settings.copy(codecPreference = preference)) },
                    shape = SegmentedButtonDefaults.itemShape(index, CodecPreference.entries.size),
                ) {
                    Text(
                        when (preference) {
                            CodecPreference.AUTO -> stringResource(Res.string.settings_codec_auto)
                            CodecPreference.H265 -> "H.265"
                            CodecPreference.H264 -> "H.264"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NetworkSection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
) {
    // 官方域名未定时 gorc.defaultSignalServer 留空（ADR-020），“留空用默认服务器”的提示就不成立，改为要求填写。
    val signalServerHint =
        if (BuildInfo.DEFAULT_SIGNAL_SERVER.isEmpty()) {
            Res.string.settings_signal_server_hint_required
        } else {
            Res.string.settings_signal_server_hint
        }
    SectionCard(title = stringResource(Res.string.settings_network_title)) {
        OutlinedTextField(
            value = settings.signalServer,
            onValueChange = { onChange(settings.copy(signalServer = it.trim())) },
            label = { Text(stringResource(Res.string.settings_signal_server)) },
            supportingText = { Text(stringResource(signalServerHint)) },
            singleLine = true,
            enabled = !settings.lanOnly,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = settings.relayServer,
            onValueChange = { onChange(settings.copy(relayServer = it.trim())) },
            label = { Text(stringResource(Res.string.settings_relay_server)) },
            placeholder = { Text(stringResource(Res.string.settings_relay_server_hint)) },
            supportingText = { Text(stringResource(Res.string.settings_relay_server_hint_own)) },
            singleLine = true,
            enabled = !settings.lanOnly,
            modifier = Modifier.fillMaxWidth(),
        )
        if (settings.relayServer.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = settings.relayUsername,
                    onValueChange = { onChange(settings.copy(relayUsername = it.trim())) },
                    label = { Text(stringResource(Res.string.settings_relay_username)) },
                    singleLine = true,
                    enabled = !settings.lanOnly,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = settings.relayCredential,
                    onValueChange = { onChange(settings.copy(relayCredential = it)) },
                    label = { Text(stringResource(Res.string.settings_relay_credential)) },
                    singleLine = true,
                    enabled = !settings.lanOnly,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        SwitchRow(
            title = stringResource(Res.string.settings_lan_only),
            hint = stringResource(Res.string.settings_lan_only_hint),
            checked = settings.lanOnly,
            onCheckedChange = { onChange(settings.copy(lanOnly = it, forceRelay = settings.forceRelay && !it)) },
        )
        SwitchRow(
            title = stringResource(Res.string.settings_lan_direct),
            hint = stringResource(Res.string.settings_lan_direct_hint),
            checked = settings.lanDirect,
            onCheckedChange = { onChange(settings.copy(lanDirect = it)) },
        )
        SwitchRow(
            title = stringResource(Res.string.settings_force_relay),
            hint = stringResource(Res.string.settings_force_relay_hint),
            checked = settings.forceRelay,
            enabled = !settings.lanOnly,
            onCheckedChange = { onChange(settings.copy(forceRelay = it)) },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    hint: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            hint?.let { Hint(it) }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 网络诊断：连接自检（docs/01 §8.5）。结果只在本页显示，不持久化。 */
@Composable
private fun SelfTestRow(run: suspend () -> SelfTestResult) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SelfTestResult?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(
            enabled = !running,
            onClick = {
                running = true
                scope.launch {
                    result = run()
                    running = false
                }
            },
        ) {
            Text(stringResource(Res.string.settings_selftest_action))
        }
        val current = result
        when {
            running -> {
                Text(stringResource(Res.string.settings_selftest_running), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            current is SelfTestResult.Passed -> {
                Text(stringResource(Res.string.settings_selftest_passed, current.elapsedMillis))
            }

            current is SelfTestResult.Failed -> {
                Text(stringResource(Res.string.settings_selftest_failed, current.code), color = MaterialTheme.colorScheme.error)
            }

            else -> {
                Text(stringResource(Res.string.settings_selftest_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
