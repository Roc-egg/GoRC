package com.go.rc.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.BuildInfo
import com.go.rc.UnattendedProblem
import com.go.rc.core.crypto.AccessPassword
import com.go.rc.core.crypto.PermanentPasswordProblem
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LabeledField
import com.go.rc.ui.components.SectionCard
import com.go.rc.ui.components.Tag
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.theme.FieldGradient
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.unattendedProblem
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.common_cancel
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_warning
import gorc.shared.generated.resources.settings_keep_awake
import gorc.shared.generated.resources.settings_keep_awake_failed
import gorc.shared.generated.resources.settings_keep_awake_hint
import gorc.shared.generated.resources.settings_permanent_password
import gorc.shared.generated.resources.settings_permanent_password_blocked
import gorc.shared.generated.resources.settings_permanent_password_change
import gorc.shared.generated.resources.settings_permanent_password_characters
import gorc.shared.generated.resources.settings_permanent_password_common
import gorc.shared.generated.resources.settings_permanent_password_failed
import gorc.shared.generated.resources.settings_permanent_password_field
import gorc.shared.generated.resources.settings_permanent_password_hint
import gorc.shared.generated.resources.settings_permanent_password_is_set
import gorc.shared.generated.resources.settings_permanent_password_letters
import gorc.shared.generated.resources.settings_permanent_password_mismatch
import gorc.shared.generated.resources.settings_permanent_password_remove
import gorc.shared.generated.resources.settings_permanent_password_repeat
import gorc.shared.generated.resources.settings_permanent_password_repetitive
import gorc.shared.generated.resources.settings_permanent_password_rules
import gorc.shared.generated.resources.settings_permanent_password_save
import gorc.shared.generated.resources.settings_permanent_password_set
import gorc.shared.generated.resources.settings_permanent_password_short
import gorc.shared.generated.resources.settings_permanent_password_temporary
import gorc.shared.generated.resources.settings_permanent_password_title
import gorc.shared.generated.resources.settings_permanent_password_warning
import gorc.shared.generated.resources.settings_unattended_autostart
import gorc.shared.generated.resources.settings_unattended_fix
import gorc.shared.generated.resources.settings_unattended_keep_running
import gorc.shared.generated.resources.settings_unattended_ready
import gorc.shared.generated.resources.settings_unattended_ready_lan
import gorc.shared.generated.resources.settings_unattended_sleep
import gorc.shared.generated.resources.settings_unattended_title
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** 无人值守（docs/01 §7.6、ADR-046）的状态与操作。 */
internal class UnattendedControls(
    val passwordSet: Boolean,
    /** 正在被控制：对方的键鼠也点得到，不能设置、更改、移除固定密码。 */
    val blocked: Boolean,
    /** 没有存下来返回 false。 */
    val onSetPassword: suspend (String) -> Boolean,
    val onRemovePassword: suspend () -> Boolean,
    /** 本机能不能防睡眠；不能时不显示那一项。 */
    val canKeepAwake: Boolean,
    /** 打开了，但系统不答应。 */
    val keepAwakeFailed: Boolean,
)

@Composable
internal fun UnattendedSection(
    controls: UnattendedControls,
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    autostart: AutostartState?,
    canKeepRunning: Boolean,
) {
    var editing by remember { mutableStateOf(false) }
    SectionCard(title = stringResource(Res.string.settings_unattended_title)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(Res.string.settings_permanent_password), style = MaterialTheme.typography.bodyLarge)
                    if (controls.passwordSet) Tag(stringResource(Res.string.settings_permanent_password_is_set))
                }
                HintText(stringResource(Res.string.settings_permanent_password_hint))
                if (controls.blocked) HintText(stringResource(Res.string.settings_permanent_password_blocked))
            }
            AppButton(
                stringResource(
                    if (controls.passwordSet) Res.string.settings_permanent_password_change else Res.string.settings_permanent_password_set,
                ),
                onClick = { editing = true },
                tone = ButtonTone.SOFT,
                enabled = !controls.blocked,
                height = 40.dp,
            )
        }
        if (controls.canKeepAwake) {
            SwitchRow(
                title = stringResource(Res.string.settings_keep_awake),
                hint = stringResource(Res.string.settings_keep_awake_hint),
                checked = settings.keepAwake,
                onCheckedChange = { onChange(settings.copy(keepAwake = it)) },
            )
            if (controls.keepAwakeFailed) {
                HintText(stringResource(Res.string.settings_keep_awake_failed), color = MaterialTheme.colorScheme.error)
            }
        }
        // 没有设固定密码时，能不能连上要看有没有人点“接受”，这一行说不准。
        if (controls.passwordSet) {
            val problem =
                unattendedProblem(
                    autostart = autostart?.enabled,
                    keepRunning = settings.keepRunning.takeIf { canKeepRunning },
                    keepAwake = settings.keepAwake.takeIf { controls.canKeepAwake && !controls.keepAwakeFailed },
                )
            // 防睡眠没有成功时，上面已经说了要去系统设置里关，这里不能再说随时可以。
            if (problem != null || !controls.keepAwakeFailed) {
                StatusRow(problem, settings.reachableBeyondLan) {
                    when (problem) {
                        UnattendedProblem.NOT_STARTED_WITH_SYSTEM -> autostart?.change(true)
                        UnattendedProblem.QUITS_WITH_WINDOW -> onChange(settings.copy(keepRunning = true))
                        UnattendedProblem.SLEEPS -> onChange(settings.copy(keepAwake = true))
                        null -> Unit
                    }
                }
            }
        }
    }
    // 弹窗开着时对方连了进来：收起来，免得对方接着填。
    LaunchedEffect(controls.blocked) { if (controls.blocked) editing = false }
    if (editing) PermanentPasswordDialog(controls, onDone = { editing = false })
}

/** 跨网络也找得到本机：有自己的信令服务器，或选了公共服务器。 */
private val AppSettings.reachableBeyondLan: Boolean
    get() = !lanOnly && (signalServer.isNotBlank() || BuildInfo.DEFAULT_SIGNAL_SERVER.isNotBlank() || usesPublicServers)

/** 现在能不能随时连上；差一步就写明会怎样，点一下补上。 */
@Composable
private fun StatusRow(
    problem: UnattendedProblem?,
    beyondLan: Boolean,
    onFix: () -> Unit,
) {
    val palette = GoRcTheme.palette
    val color = if (problem == null) palette.lan else palette.relay
    val text =
        when (problem) {
            UnattendedProblem.NOT_STARTED_WITH_SYSTEM -> Res.string.settings_unattended_autostart
            UnattendedProblem.QUITS_WITH_WINDOW -> Res.string.settings_unattended_keep_running
            UnattendedProblem.SLEEPS -> Res.string.settings_unattended_sleep
            null -> if (beyondLan) Res.string.settings_unattended_ready else Res.string.settings_unattended_ready_lan
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(color.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            painterResource(if (problem == null) Res.drawable.ic_check else Res.drawable.ic_warning),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(18.dp),
        )
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (problem != null) TextAction(stringResource(Res.string.settings_unattended_fix), onFix)
    }
}

@Composable
private fun PermanentPasswordDialog(
    controls: UnattendedControls,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<StringResource?>(null) }
    val first = remember { FocusRequester() }
    val second = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.requestFocus() }

    fun run(action: suspend () -> Boolean) {
        working = true
        scope.launch {
            if (action()) onDone() else problem = Res.string.settings_permanent_password_failed
            working = false
        }
    }

    val submit: () -> Unit = {
        val found = AccessPassword.validatePermanent(password)?.message
        when {
            working -> Unit
            found != null -> problem = found
            password != repeated -> problem = Res.string.settings_permanent_password_mismatch
            else -> run { controls.onSetPassword(password) }
        }
    }
    AppDialog(onDismiss = onDone) { _, _ ->
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(Res.string.settings_permanent_password_title), style = MaterialTheme.typography.titleMedium)
            PasswordField(password, Res.string.settings_permanent_password_field, first, ImeAction.Next, { second.requestFocus() }) {
                password = it
                problem = null
            }
            PasswordField(repeated, Res.string.settings_permanent_password_repeat, second, ImeAction.Done, submit) {
                repeated = it
                problem = null
            }
            val shown = problem
            if (shown != null) {
                HintText(stringResource(shown), color = MaterialTheme.colorScheme.error)
            } else {
                HintText(stringResource(Res.string.settings_permanent_password_rules))
            }
            HintText(stringResource(Res.string.settings_permanent_password_warning), color = GoRcTheme.palette.relay)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(stringResource(Res.string.common_cancel), onDone, Modifier.weight(1f), tone = ButtonTone.SOFT)
                AppButton(
                    stringResource(Res.string.settings_permanent_password_save),
                    onClick = submit,
                    enabled = password.isNotEmpty() && repeated.isNotEmpty() && !working,
                    modifier = Modifier.weight(1f),
                )
            }
            if (controls.passwordSet) {
                TextAction(
                    stringResource(Res.string.settings_permanent_password_remove),
                    onClick = { run(controls.onRemovePassword) },
                    enabled = !working,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun PasswordField(
    value: String,
    label: StringResource,
    focus: FocusRequester,
    imeAction: ImeAction,
    onAction: () -> Unit,
    onChange: (String) -> Unit,
) {
    LabeledField(
        value = value,
        onValueChange = { onChange(it.limitTo(MAX_PASSWORD_LENGTH)) },
        label = stringResource(label),
        border = FieldGradient,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        keyboardActions = KeyboardActions(onNext = { onAction() }, onDone = { onAction() }),
        modifier = Modifier.fillMaxWidth(),
        fieldModifier = Modifier.focusRequester(focus),
    )
}

private val PermanentPasswordProblem.message: StringResource
    get() =
        when (this) {
            PermanentPasswordProblem.TOO_SHORT -> Res.string.settings_permanent_password_short
            PermanentPasswordProblem.TOO_REPETITIVE -> Res.string.settings_permanent_password_repetitive
            PermanentPasswordProblem.NO_LETTERS -> Res.string.settings_permanent_password_letters
            PermanentPasswordProblem.UNSUPPORTED_CHARACTER -> Res.string.settings_permanent_password_characters
            PermanentPasswordProblem.TOO_COMMON -> Res.string.settings_permanent_password_common
            PermanentPasswordProblem.LOOKS_TEMPORARY -> Res.string.settings_permanent_password_temporary
        }

/** 与主控端的密码框相同（PasswordDialog）：设得更长也输不进去。 */
private const val MAX_PASSWORD_LENGTH = 128
