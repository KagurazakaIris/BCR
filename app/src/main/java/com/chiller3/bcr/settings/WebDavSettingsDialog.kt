// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.chiller3.bcr.R
import com.chiller3.bcr.webdav.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import javax.net.ssl.SSLException

internal data class WebDavStatus(
    val pending: Int = 0,
    val blocked: Int = 0,
    val otherDestination: Int = 0,
    val error: String? = null,
    val blockedFile: String? = null,
)

private data class WebDavTestInput(val directory: String, val username: String, val password: String)

private data class WebDavTestResult(
    val input: WebDavTestInput,
    val error: IOException? = null,
    val cleanupWarning: WebDavClient.TestCleanupFailure? = null,
)

@Composable
internal fun WebDavSettingsDialog(
    initialEnabled: Boolean,
    enableOnSave: Boolean,
    initialAddress: String,
    initialUsername: String,
    initialPassword: String,
    status: WebDavStatus,
    onSave: suspend (Boolean, String, String, String) -> Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val enabled = initialEnabled || enableOnSave
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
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
    val sameDestination = directory.orEmpty() == initialAddress && username == initialUsername
    val busy = saving || testing
    var testResult by remember { mutableStateOf<WebDavTestResult?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val result = testResult?.takeIf {
        it.input.directory == directory && it.input.username == username &&
                it.input.password == password
    }
    if (result != null && !testing) {
        val issue = result.error ?: result.cleanupWarning
        val message = issue?.let { webDavTestErrorText(it) } ?: stringResource(R.string.webdav_test_success)
        LaunchedEffect(result, message) {
            snackbarHostState.showSnackbar(
                message = message,
                withDismissAction = true,
                duration = if (issue == null) SnackbarDuration.Short else SnackbarDuration.Long,
            )
        }
    }

    AlertDialog(
        title = { Text(text = stringResource(R.string.webdav_destination)) },
        text = {
            WebDavDialogBody(snackbarHostState) {
                OutlinedTextField(
                    state = addressState,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = stringResource(R.string.webdav_address_label)) },
                    enabled = !busy,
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
                    enabled = !busy,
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
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )

                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            val testDirectory = directory ?: return@OutlinedButton
                            val input = WebDavTestInput(testDirectory, username, password)
                            testing = true
                            testResult = null
                            scope.launch {
                                try {
                                    testResult = withContext(Dispatchers.IO) {
                                        try {
                                            val warning = WebDavClient(
                                                directory = URI.create(input.directory),
                                                username = input.username,
                                                password = input.password,
                                                connect = { it.openConnection() as HttpURLConnection },
                                                checkActive = { ensureActive() },
                                            ).testUpload()
                                            WebDavTestResult(input, cleanupWarning = warning)
                                        } catch (e: IOException) {
                                            WebDavTestResult(input, e)
                                        }
                                    }
                                } finally {
                                    testing = false
                                }
                            }
                        },
                        enabled = !busy && directory != null && !usernameError,
                    ) {
                        Text(text = stringResource(R.string.webdav_test_upload))
                    }
                    if (testing) {
                        val running = stringResource(R.string.webdav_test_running)
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp).semantics { contentDescription = running },
                            strokeWidth = 2.dp,
                        )
                    }
                }

                if (sameDestination) {
                    val canRetry = initialEnabled &&
                            password == initialPassword && status.pending > 0
                    WebDavQueueStatus(
                        status = status,
                        onRetry = onRetry.takeIf { canRetry },
                        busy = busy,
                    )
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
                enabled = !busy && addressError == null && !usernameError,
            ) {
                Text(text = stringResource(if (enableOnSave) {
                    R.string.webdav_save_and_enable
                } else {
                    android.R.string.ok
                }))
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

@Composable
private fun WebDavDialogBody(
    snackbarHostState: SnackbarHostState,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(state = rememberScrollState()),
            content = content,
        )
        Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.TopCenter) {
            SnackbarHost(hostState = snackbarHostState)
        }
    }
}

@Composable
private fun WebDavQueueStatus(status: WebDavStatus, onRetry: (() -> Unit)?, busy: Boolean) {
    Text(
        text = stringResource(R.string.webdav_status_pending, status.pending),
        modifier = Modifier.padding(top = 16.dp),
    )
    if (status.blocked > 0) {
        Text(text = stringResource(R.string.webdav_status_failed, status.blocked))
    }
    if (status.otherDestination > 0) {
        Text(text = stringResource(R.string.webdav_status_previous_destination, status.otherDestination))
    }
    status.error?.let { error ->
        Text(
            text = webDavErrorText(error),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
    status.blockedFile?.let { filename ->
        SelectionContainer {
            Text(
                text = stringResource(R.string.webdav_status_failed_file, filename),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (onRetry != null) {
        TextButton(onClick = onRetry, enabled = !busy) {
            Text(text = stringResource(R.string.webdav_retry))
        }
    }
}

@Composable
private fun webDavTestErrorText(error: Throwable): String {
    if (error is WebDavClient.TestCleanupFailure) {
        val message = if (error.verified) {
            R.string.webdav_test_verified_cleanup_failed
        } else {
            R.string.webdav_test_cleanup_failed
        }
        val reason = when (val cause = error.cause) {
            is WebDavClient.HttpFailure -> if (cause.status > 0) {
                stringResource(R.string.webdav_status_error_http, cause.status.toString())
            } else {
                stringResource(R.string.webdav_test_network_failed)
            }
            is SSLException -> stringResource(R.string.webdav_status_error_tls)
            else -> stringResource(R.string.webdav_test_network_failed)
        }
        return stringResource(message, error.filename, reason)
    }

    val reason = when (error) {
        is WebDavClient.VerificationFailure -> stringResource(R.string.webdav_status_error_verification)
        is SSLException -> stringResource(R.string.webdav_status_error_tls)
        is WebDavClient.HttpFailure -> when (error.status) {
            401 -> stringResource(R.string.webdav_test_auth_failed)
            403 -> stringResource(R.string.webdav_test_access_denied)
            else -> stringResource(R.string.webdav_status_error_http, error.status.toString())
        }
        else -> stringResource(R.string.webdav_test_network_failed)
    }
    return stringResource(R.string.webdav_test_failed, reason)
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
