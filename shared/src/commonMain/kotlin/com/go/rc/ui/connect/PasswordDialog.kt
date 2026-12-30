package com.go.rc.ui.connect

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.AppDialog
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.LabeledField
import com.go.rc.ui.session.PasswordPrompt
import com.go.rc.ui.theme.FieldGradient
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.common_cancel
import gorc.shared.generated.resources.connect_password_hint
import gorc.shared.generated.resources.connect_password_label
import gorc.shared.generated.resources.connect_password_submit
import gorc.shared.generated.resources.connect_password_title
import gorc.shared.generated.resources.connect_password_trust_refused
import org.jetbrains.compose.resources.stringResource

/**
 * 主控端输入对方临时密码（docs/01 §7.2）。密码只交给握手（SPAKE2+），不保存、不写日志。
 * [trustRefused]：原本要免密连接、但对方没有信任本机，说明为什么又要输入密码。
 */
@Composable
internal fun PasswordDialog(
    prompt: PasswordPrompt,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) = PasswordDialog(prompt.request.target.label, prompt.trustRefused, onSubmit, onDismiss)

@Composable
private fun PasswordDialog(
    deviceIdText: String,
    trustRefused: Boolean,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    // 弹出来就是为了输入密码，直接可以打字。
    LaunchedEffect(Unit) { focus.requestFocus() }
    val submit = { if (password.isNotBlank()) onSubmit(password) }
    AppDialog(onDismiss = onDismiss) { _, _ ->
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(Res.string.connect_password_title, deviceIdText), style = MaterialTheme.typography.titleMedium)
            if (trustRefused) {
                Text(stringResource(Res.string.connect_password_trust_refused), style = MaterialTheme.typography.bodyMedium)
            }
            LabeledField(
                value = password,
                onValueChange = { password = it.take(MAX_PASSWORD_LENGTH) },
                label = stringResource(Res.string.connect_password_label),
                hint = stringResource(Res.string.connect_password_hint),
                border = FieldGradient,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
                fieldModifier = Modifier.focusRequester(focus),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton(stringResource(Res.string.common_cancel), onDismiss, Modifier.weight(1f), tone = ButtonTone.SOFT)
                AppButton(
                    stringResource(Res.string.connect_password_submit),
                    onClick = submit,
                    enabled = password.isNotBlank(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 固定密码也不会超过这个长度；限制输入避免把超长文本交给 Argon2id。 */
private const val MAX_PASSWORD_LENGTH = 128
