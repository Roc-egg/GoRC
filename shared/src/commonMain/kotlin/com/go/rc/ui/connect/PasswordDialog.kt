package com.go.rc.ui.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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
    deviceIdText: String,
    trustRefused: Boolean,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val submit = { if (password.isNotBlank()) onSubmit(password) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.connect_password_title, deviceIdText)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (trustRefused) Text(stringResource(Res.string.connect_password_trust_refused))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(MAX_PASSWORD_LENGTH) },
                    label = { Text(stringResource(Res.string.connect_password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(Res.string.connect_password_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = submit, enabled = password.isNotBlank()) { Text(stringResource(Res.string.connect_password_submit)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.common_cancel)) }
        },
    )
}

/** 固定密码也不会超过这个长度；限制输入避免把超长文本交给 Argon2id。 */
private const val MAX_PASSWORD_LENGTH = 128
