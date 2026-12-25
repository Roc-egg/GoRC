package com.go.rc.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.go.rc.AutoUnlockState
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LabeledField
import com.go.rc.ui.theme.FieldGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.common_cancel
import gorc.shared.generated.resources.settings_auto_unlock
import gorc.shared.generated.resources.settings_auto_unlock_approval
import gorc.shared.generated.resources.settings_auto_unlock_failed
import gorc.shared.generated.resources.settings_auto_unlock_hint
import gorc.shared.generated.resources.settings_auto_unlock_password
import gorc.shared.generated.resources.settings_auto_unlock_password_hint
import gorc.shared.generated.resources.settings_auto_unlock_rejected
import gorc.shared.generated.resources.settings_auto_unlock_submit
import gorc.shared.generated.resources.settings_auto_unlock_wrong
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 自动解锁的状态与操作（ADR-035），由 [com.go.rc.AutoUnlock] 提供；本机不支持时设置里不显示。 */
internal class AutoUnlockControls(
    val state: AutoUnlockState,
    /** 验证并保存登录密码；密码不对返回 false，没有保存成功返回 null。 */
    val onEnable: suspend (String) -> Boolean?,
    val onDisable: suspend () -> Unit,
)

/** [enabled] 为 false 表示正在被控，不能修改；[needsApproval] 为“被控时需要我确认”开着。 */
@Composable
internal fun AutoUnlockOption(
    controls: AutoUnlockControls,
    enabled: Boolean,
    needsApproval: Boolean,
) {
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    SwitchRow(
        title = stringResource(Res.string.settings_auto_unlock),
        hint = stringResource(Res.string.settings_auto_unlock_hint),
        checked = controls.state == AutoUnlockState.ON,
        enabled = enabled,
        onCheckedChange = { on -> if (on) asking = true else scope.launch { controls.onDisable() } },
    )
    if (controls.state == AutoUnlockState.REJECTED) {
        HintText(stringResource(Res.string.settings_auto_unlock_rejected), color = MaterialTheme.colorScheme.error)
    }
    // 锁着的时候没有人能点“接受”，这两项一起开着等于没有用。
    if (controls.state == AutoUnlockState.ON && needsApproval) HintText(stringResource(Res.string.settings_auto_unlock_approval))
    if (asking) LoginPasswordDialog(controls.onEnable, onDone = { asking = false })
}

@Composable
private fun LoginPasswordDialog(
    onSubmit: suspend (String) -> Boolean?,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<StringResource?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val submit: () -> Unit = {
        if (password.isNotEmpty() && !checking) {
            checking = true
            scope.launch {
                when (onSubmit(password)) {
                    true -> onDone()
                    false -> problem = Res.string.settings_auto_unlock_wrong
                    null -> problem = Res.string.settings_auto_unlock_failed
                }
                checking = false
            }
        }
    }
    AppDialog(onDismiss = onDone) { _, _ ->
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(Res.string.settings_auto_unlock), style = MaterialTheme.typography.titleMedium)
            LabeledField(
                value = password,
                onValueChange = {
                    password = it.limitTo(MAX_LOGIN_PASSWORD)
                    problem = null
                },
                label = stringResource(Res.string.settings_auto_unlock_password),
                hint = stringResource(Res.string.settings_auto_unlock_password_hint),
                border = FieldGradient,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
                fieldModifier = Modifier.focusRequester(focus),
            )
            problem?.let { HintText(stringResource(it), color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(stringResource(Res.string.common_cancel), onDone, Modifier.weight(1f), tone = ButtonTone.SOFT)
                AppButton(
                    stringResource(Res.string.settings_auto_unlock_submit),
                    onClick = submit,
                    enabled = password.isNotEmpty() && !checking,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private const val MAX_LOGIN_PASSWORD = 256
