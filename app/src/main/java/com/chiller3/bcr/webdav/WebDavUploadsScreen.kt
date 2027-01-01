/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.webdav

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.chiller3.bcr.R
import com.chiller3.bcr.ui.AppScreen
import com.chiller3.bcr.ui.BetterSegmentedShapes
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.PreferenceDefaults
import com.chiller3.bcr.ui.betterSegmentedShapes
import com.chiller3.bcr.webdav.WebDavQueue.UploadSnapshot
import com.chiller3.bcr.webdav.WebDavQueue.UploadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date

@Composable
internal fun WebDavUploadsScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val queue = remember(context) { WebDavQueue(context) }

    var items by remember { mutableStateOf<List<UploadSnapshot>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var loadingFailed by remember { mutableStateOf(false) }
    var retrying by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(queue, lifecycleOwner, reloadKey) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            coroutineScope {
                val wake = Channel<Unit>(Channel.CONFLATED)
                val changesJob = launch {
                    WebDavQueue.changes.drop(1).collect { wake.trySend(Unit) }
                }
                try {
                    while (isActive) {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { queue.uploadSnapshots() }
                        }
                        // Keep the last good snapshot if a read fails transiently.
                        result.onSuccess {
                            items = it
                            loaded = true
                            loadingFailed = false
                        }.onFailure { loadingFailed = true }
                        withTimeoutOrNull(2_000L) { wake.receive() }
                        while (wake.tryReceive().isSuccess) {
                            // Coalesce updates that arrived during the reload.
                        }
                    }
                } finally {
                    changesJob.cancel()
                    wake.close()
                }
            }
        }
    }

    val retryFailed = stringResource(R.string.webdav_uploads_retry_failed)
    fun retry(id: String?) {
        if (retrying) return
        retrying = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { queue.retry(id) }.isSuccess
            }
            retrying = false
            reloadKey++
            if (!ok) {
                snackbarHostState.showSnackbar(retryFailed)
            }
        }
    }

    AppScreen(
        title = { Text(text = stringResource(R.string.webdav_uploads_title)) },
        onBack = onBack,
        actions = {
            TextButton(
                onClick = { retry(null) },
                enabled = loaded && !retrying && items.any { it.canRetry },
            ) {
                Text(text = stringResource(R.string.webdav_retry))
            }
        },
        snackbarHostState = snackbarHostState,
    ) { params ->
        WebDavUploadsContent(
            items = items,
            loaded = loaded,
            loadingFailed = loadingFailed,
            retrying = retrying,
            onRetry = { id -> retry(id) },
            contentPadding = params.contentPadding,
        )
    }
}

@Composable
private fun WebDavUploadsContent(
    items: List<UploadSnapshot>,
    loaded: Boolean,
    loadingFailed: Boolean,
    retrying: Boolean,
    onRetry: (String) -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    PreferenceColumn(contentPadding = contentPadding) {
        if (loadingFailed) {
            item(key = "load_failure") {
                Text(
                    text = stringResource(R.string.webdav_uploads_load_failed),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        if (!loaded && !loadingFailed) {
            item(key = "loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
        } else if (loaded && items.isEmpty() && !loadingFailed) {
            item(key = "empty") {
                Preference(
                    onClick = {},
                    shapes = BetterSegmentedShapes.single(),
                    colors = PreferenceDefaults.preferenceInfoColors(),
                    title = {
                        Text(text = stringResource(R.string.webdav_uploads_empty_title))
                    },
                )
            }
        } else if (loaded) {
            itemsIndexed(
                items = items,
                key = { _, item -> item.id },
            ) { index, item ->
                UploadPreference(
                    item = item,
                    shapes = betterSegmentedShapes(index, items.size),
                    retrying = retrying,
                    onRetry = { onRetry(item.id) },
                )
            }
        }
    }
}

@Composable
private fun UploadPreference(
    item: UploadSnapshot,
    shapes: ListItemShapes,
    retrying: Boolean,
    onRetry: () -> Unit,
) {
    val label = item.label?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.webdav_uploads_untitled)
    val stateColor = when (item.state) {
        UploadState.FAILED -> MaterialTheme.colorScheme.error
        UploadState.CHECKING, UploadState.UPLOADING, UploadState.RETRYING ->
            MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val createdAtText = remember(item.createdAt) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(item.createdAt))
    }

    Preference(
        onClick = {},
        shapes = shapes,
        title = {
            Text(
                text = label,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        summary = {
            Column {
                Text(
                    text = uploadStateText(item.state),
                    style = MaterialTheme.typography.labelLarge,
                    color = stateColor,
                )

                val details = ArrayList<String>()
                val fileIndex = item.fileIndex
                val fileCount = item.fileCount
                if (fileIndex != null && fileCount != null && fileCount > 0) {
                    details.add(
                        stringResource(
                            R.string.webdav_uploads_file_of,
                            fileIndex,
                            fileCount,
                        )
                    )
                }
                if (item.state == UploadState.UPLOADING || item.state == UploadState.CHECKING) {
                    item.percent?.let { percent ->
                        details.add(
                            stringResource(
                                R.string.webdav_uploads_percent,
                                percent.coerceIn(0, 100),
                            )
                        )
                    }
                }
                if (details.isNotEmpty()) {
                    Text(
                        text = details.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                val errorText = uploadErrorText(item.error)
                if (item.state == UploadState.FAILED || errorText != null) {
                    Text(
                        text = errorText ?: stringResource(R.string.webdav_status_error_unknown),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    item.fileName?.let { name ->
                        Text(
                            text = stringResource(R.string.webdav_status_failed_file, name),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }

                when (item.state) {
                    UploadState.UPLOADING, UploadState.CHECKING -> {
                        val percent = item.percent?.coerceIn(0, 100)
                        if (percent != null) {
                            LinearProgressIndicator(
                                progress = { percent / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                            )
                        }
                    }
                    else -> {}
                }

                Text(
                    text = stringResource(R.string.webdav_uploads_created, createdAtText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )

                if (item.canRetry) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onRetry, enabled = !retrying) {
                            Text(text = stringResource(R.string.webdav_uploads_retry_one))
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun uploadStateText(state: UploadState): String = when (state) {
    UploadState.WAITING_TRANSCRIPTION ->
        stringResource(R.string.webdav_uploads_state_waiting_transcription)
    UploadState.QUEUED -> stringResource(R.string.webdav_uploads_state_queued)
    UploadState.CHECKING -> stringResource(R.string.webdav_uploads_state_checking)
    UploadState.UPLOADING -> stringResource(R.string.webdav_uploads_state_uploading)
    UploadState.RETRYING -> stringResource(R.string.webdav_uploads_state_retrying)
    UploadState.FAILED -> stringResource(R.string.webdav_uploads_state_failed)
    UploadState.PAUSED -> stringResource(R.string.webdav_uploads_state_paused)
    UploadState.OTHER_DESTINATION ->
        stringResource(R.string.webdav_uploads_state_other_destination)
    UploadState.COMPLETED -> stringResource(R.string.webdav_uploads_state_completed)
}

@Composable
private fun uploadErrorText(code: String?): String? = when {
    code == null || code.isBlank() -> null
    code == "verification" -> stringResource(R.string.webdav_status_error_verification)
    code == "tls" -> stringResource(R.string.webdav_status_error_tls)
    code == "local" -> stringResource(R.string.webdav_status_error_local)
    code == "transcription" -> stringResource(R.string.transcription_failed)
    code == "transcription_model" -> stringResource(R.string.webdav_status_transcription_model)
    code == "transcription_disabled" -> stringResource(R.string.webdav_uploads_transcription_disabled)
    code == "local_transcript" -> stringResource(R.string.webdav_uploads_local_transcript_failed)
    code == "timeout" -> stringResource(R.string.webdav_uploads_error_timeout)
    code == "network" -> stringResource(R.string.webdav_uploads_error_network)
    code == "io" -> stringResource(R.string.webdav_uploads_error_io)
    code.startsWith("http:") &&
        code.removePrefix("http:").toIntOrNull()?.let { it in 100..599 } == true ->
        stringResource(R.string.webdav_status_error_http, code.removePrefix("http:"))
    else -> stringResource(R.string.webdav_status_error_unknown)
}
