package dev.virtmanager.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.virtmanager.android.R
import dev.virtmanager.android.data.HostKeyPrompt
import dev.virtmanager.android.ui.theme.MonoStyle

/**
 * The command that prints the host's ed25519 key fingerprint, for the user to compare with the
 * one shown. It is passed to the translated message as an argument, so that no translation can
 * change it.
 */
private const val HOST_KEY_FINGERPRINT_COMMAND = "ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub"

@Composable
fun HostKeyDialog(prompt: HostKeyPrompt) {
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(if (prompt.changed) Icons.Outlined.GppMaybe else Icons.Outlined.Fingerprint, null) },
        title = { Text(stringResource(if (prompt.changed) R.string.host_key_changed_title else R.string.host_key_unknown_title)) },
        text = {
            Column {
                prompt.hop?.let {
                    Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp))
                }
                val address = "${prompt.host}:${prompt.port}"
                Text(
                    if (prompt.changed)
                        stringResource(R.string.host_key_changed_message, address)
                    else
                        stringResource(R.string.host_key_unknown_message, address, HOST_KEY_FINGERPRINT_COMMAND),
                )
                Spacer(Modifier.height(12.dp))
                Text(prompt.keyType, style = MaterialTheme.typography.labelLarge)
                Text(prompt.fingerprint, style = MonoStyle)
            }
        },
        confirmButton = {
            Button(
                onClick = { prompt.respond(true) },
                colors = if (prompt.changed) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
            ) { Text(stringResource(if (prompt.changed) R.string.host_key_trust_new else R.string.host_key_trust)) }
        },
        dismissButton = { TextButton(onClick = { prompt.respond(false) }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
fun PasswordDialog(title: String, message: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    // The dialog is a window of its own; this leaves the flag of the screen below it alone.
    val securePolicy = if (blockScreenshots()) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = securePolicy),
        title = { Text(title) },
        text = {
            Column {
                Text(message)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(R.string.password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(value) }, enabled = value.isNotEmpty()) { Text(stringResource(R.string.password_connect)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    extra: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(message)
                extra?.invoke()
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initial: String = "",
    confirmLabel: String = stringResource(R.string.action_ok),
    keyboardType: KeyboardType = KeyboardType.Text,
    validate: (String) -> Boolean = { it.isNotBlank() },
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(label) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            )
        },
        confirmButton = { Button(onClick = { onConfirm(value.trim()) }, enabled = validate(value)) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
