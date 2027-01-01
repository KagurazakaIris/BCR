// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.chiller3.bcr.R
import com.chiller3.bcr.webdav.WebDavClient
import kotlinx.coroutines.launch
import java.net.URI

internal data class WebDavStatus(
    val pending: Int = 0,
    val blocked: Int = 0,
    val otherDestination: Int = 0,
    val error: String? = null,
    val blockedFile: String? = null,
)

@Composable
internal fun WebDavSettingsDialog(
    initialEnabled: Boolean,
    initialAddress: String,
    initialUsername: String,
    initialPassword: String,
    status: WebDavStatus,
    onSave: suspend (Boolean, String, String, String) -> Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var enabled by rememberSaveable { mutableStateOf(initialEnabled) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val addressState = rememberTextFieldState(initialText = initialAddress)
    val usernameState = rememberTextFieldState(initialText = initialUsername)
    val address = addressState.text.toString()
    val username = usernameState.text.toString().trim()
    val directory = runCatching { WebDavClient.directory(address).toASCIIString() }.getOrNull()
    // Do not carry saved credentials over to an edited URL or username, or write them to a Bundle.
    var password by remember(directory ?: address, username) {
        mutableStateOf(if (directory == initialAddress && username == initialUsername) {
            initialPassword
        } else {
            ""
        })
    }
    val addressError = validateAddress(address, enabled)
    val errorMessage = addressError?.let { stringResource(it.messageRes) }
    val usernameError = ':' in username || (username.isEmpty() && password.isNotEmpty())

    AlertDialog(
        title = { Text(text = stringResource(R.string.pref_webdav_name)) },
        text = {
            Column(modifier = Modifier.verticalScroll(state = rememberScrollState())) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.webdav_enabled),
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        enabled = !saving,
                    )
                }

                OutlinedTextField(
                    state = addressState,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.webdav_address_label)) },
                    enabled = !saving,
                    isError = addressError != null,
                    supportingText = {
                        errorMessage?.let { Text(text = it) }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
                    lineLimits = TextFieldLineLimits.SingleLine,
                )

                OutlinedTextField(
                    state = usernameState,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.webdav_username_label)) },
                    enabled = !saving,
                    isError = usernameError,
                    supportingText = {
                        if (usernameError) Text(text = stringResource(R.string.webdav_error_username))
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        autoCorrectEnabled = false,
                    ),
                    lineLimits = TextFieldLineLimits.SingleLine,
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.webdav_password_label)) },
                    enabled = !saving,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )

                Text(
                    text = stringResource(R.string.webdav_status_pending, status.pending),
                    modifier = Modifier.padding(top = 16.dp),
                )
                Text(text = stringResource(R.string.webdav_status_blocked, status.blocked))
                Text(
                    text = stringResource(
                        R.string.webdav_status_other_destination,
                        status.otherDestination,
                    ),
                )
                status.error?.let { error ->
                    Text(
                        text = webDavErrorText(error),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                status.blockedFile?.let { filename ->
                    SelectionContainer {
                        Text(text = filename, style = MaterialTheme.typography.bodySmall)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onRetry,
                        enabled = !saving && initialEnabled && status.pending > 0,
                    ) {
                        Text(text = stringResource(R.string.webdav_retry))
                    }
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    saving = true
                    scope.launch {
                        try {
                            if (onSave(enabled, address, username, password)) onDismiss()
                        } finally {
                            saving = false
                        }
                    }
                },
                enabled = !saving && addressError == null && !usernameError,
            ) {
                Text(text = stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    )
}

private enum class AddressError(@StringRes val messageRes: Int) {
    REQUIRED(R.string.webdav_error_url_required),
    NOT_HTTPS(R.string.webdav_error_url_https),
    INVALID(R.string.webdav_error_url_invalid),
}

private fun validateAddress(address: String, enabled: Boolean): AddressError? {
    val trimmed = address.trim()
    if (trimmed.isEmpty()) {
        return if (enabled) AddressError.REQUIRED else null
    }

    val uri = try {
        URI(trimmed)
    } catch (_: Exception) {
        return AddressError.INVALID
    }

    if (!uri.scheme.equals("https", ignoreCase = true)) {
        return AddressError.NOT_HTTPS
    }

    return if (runCatching { WebDavClient.directory(trimmed) }.isSuccess) null else AddressError.INVALID
}

@Composable
private fun webDavErrorText(error: String): String = when {
    error == "verification" -> stringResource(R.string.webdav_status_error_verification)
    error == "tls" -> stringResource(R.string.webdav_status_error_tls)
    error == "local" -> stringResource(R.string.webdav_status_error_local)
    error == "transcription" -> stringResource(R.string.transcription_failed)
    error == "transcription_model" -> stringResource(R.string.webdav_status_transcription_model)
    error.startsWith("http:") && error.length > "http:".length ->
        stringResource(R.string.webdav_status_error_http, error.removePrefix("http:"))
    else -> stringResource(R.string.webdav_status_error_unknown)
}
