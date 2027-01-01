/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.content.ClipData
import android.content.Intent
import android.text.format.Formatter
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.chiller3.bcr.R
import com.chiller3.bcr.RecorderProvider
import com.chiller3.bcr.ui.AppScreen
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceCategory
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.PreferenceDefaults
import com.chiller3.bcr.ui.betterSegmentedShapes
import com.chiller3.bcr.ui.theme.Icons
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private const val TAG = "RecordingsScreen"

@Composable
internal fun RecordingsScreen(
    onBack: () -> Unit,
    viewModel: RecordingsViewModel = viewModel(),
) {
    val listState by viewModel.listState.collectAsStateWithLifecycle()
    val detailsState by viewModel.details.collectAsStateWithLifecycle()
    val alerts by viewModel.alerts.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val isChanging by viewModel.isChanging.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val shareFailedMessage = stringResource(R.string.recordings_share_failed)

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.refresh()
                Lifecycle.Event.ON_STOP -> viewModel.pausePlayback()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.alerts.collect { pendingAlerts ->
            val alert = pendingAlerts.firstOrNull() ?: return@collect
            val message = resources.getString(
                when (alert.kind) {
                    RecordingsAlert.Kind.REFRESH_FAILED -> R.string.recordings_refresh_failed
                    RecordingsAlert.Kind.RENAME_FAILED -> R.string.recordings_rename_failed
                    RecordingsAlert.Kind.TRANSCRIPTION_PENDING -> R.string.recordings_rename_transcription_pending
                    RecordingsAlert.Kind.DELETE_FAILED -> R.string.recordings_delete_failed
                    RecordingsAlert.Kind.PLAYBACK_FAILED -> R.string.recordings_playback_failed
                }
            )
            snackbarHostState.showSnackbar(message = message, withDismissAction = true)
            viewModel.acknowledgeAlert(alert.id)
        }
    }

    val details = detailsState
    var showMenu by rememberSaveable { mutableStateOf(false) }
    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(details == null) {
        if (details == null) {
            showMenu = false
            showRenameDialog = false
            showDeleteDialog = false
        }
    }

    BackHandler(enabled = details != null) {
        viewModel.closeRecording()
    }

    fun shareRecording(recording: LibraryRecording) {
        try {
            val shareUri = RecorderProvider.fromOrigUri(recording.uri)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = recording.mimeType.ifBlank { "audio/*" }
                putExtra(Intent.EXTRA_STREAM, shareUri)
                clipData = ClipData.newRawUri(recording.name, shareUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, null).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.w(TAG, "Could not share recording (${e.javaClass.simpleName})")
            coroutineScope.launch {
                snackbarHostState.showSnackbar(
                    message = shareFailedMessage,
                    withDismissAction = true,
                )
            }
        }
    }

    AppScreen(
        title = {
            Text(
                text = details?.recording?.name ?: stringResource(R.string.recordings_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        onBack = {
            if (details != null) {
                viewModel.closeRecording()
            } else {
                onBack()
            }
        },
        snackbarHostState = snackbarHostState,
        actions = {
            if (details == null) {
                IconButton(
                    onClick = { viewModel.refresh() },
                    enabled = !isChanging && !listState.isLoading && !listState.isRefreshing,
                ) {
                    Icon(
                        imageVector = RecordingsIcons.Refresh,
                        contentDescription = stringResource(R.string.recordings_refresh),
                    )
                }
            } else {
                val recording = details.recording
                IconButton(onClick = { shareRecording(recording) }, enabled = !isChanging) {
                    Icon(
                        imageVector = RecordingsIcons.Share,
                        contentDescription = stringResource(R.string.recordings_share),
                    )
                }
                IconButton(onClick = { showMenu = true }, enabled = !isChanging) {
                    Icon(
                        imageVector = Icons.MoreVert,
                        contentDescription = stringResource(R.string.recordings_more_actions),
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    properties = PopupProperties(
                        clippingEnabled = false,
                        focusable = true,
                    ),
                ) {
                    DropdownMenuItem(
                        text = { Text(text = stringResource(R.string.recordings_rename)) },
                        onClick = {
                            showMenu = false
                            showRenameDialog = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(text = stringResource(R.string.recordings_delete)) },
                        onClick = {
                            showMenu = false
                            showDeleteDialog = true
                        },
                    )
                }
            }
        },
    ) { params ->
        if (details == null) {
            RecordingsListContent(
                state = listState,
                onOpen = viewModel::openRecording,
                onRetry = viewModel::refresh,
                contentPadding = params.contentPadding,
            )
        } else {
            RecordingDetailsContent(
                details = details,
                playbackState = playbackState,
                onTogglePlayback = viewModel::togglePlayback,
                onSeek = viewModel::seekPlayback,
                onRetryMetadata = viewModel::retryMetadata,
                onRetryTranscript = viewModel::retryTranscript,
                contentPadding = params.contentPadding,
            )
        }
    }

    if (details != null && showRenameDialog) {
        RenameRecordingDialog(
            recording = details.recording,
            onDismiss = { showRenameDialog = false },
            onConfirm = { name, includeCompanions ->
                showRenameDialog = false
                viewModel.renameSelected(name, includeCompanions)
            },
        )
    }

    if (details != null && showDeleteDialog) {
        DeleteRecordingDialog(
            recording = details.recording,
            onDismiss = { showDeleteDialog = false },
            onConfirm = { includeCompanions ->
                showDeleteDialog = false
                viewModel.deleteSelected(includeCompanions)
            },
        )
    }
}

@Composable
private fun RecordingsListContent(
    state: RecordingsListState,
    onOpen: (LibraryRecording) -> Unit,
    onRetry: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val context = LocalContext.current

    Box(modifier = Modifier.fillMaxSize()) {
        when {
            state.isLoading && state.recordings.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            state.loadFailed && state.recordings.isEmpty() -> {
                CenteredMessage(
                    message = stringResource(R.string.recordings_load_failed),
                    actionLabel = stringResource(R.string.recordings_retry),
                    onAction = onRetry,
                )
            }
            state.recordings.isEmpty() -> {
                CenteredMessage(message = stringResource(R.string.recordings_empty))
            }
            else -> {
                PreferenceColumn(contentPadding = contentPadding) {
                    itemsIndexed(
                        items = state.recordings,
                        key = { _, recording -> recording.uri.toString() },
                    ) { index, recording ->
                        val timestamp = remember(recording.lastModified) {
                            formatTimestamp(recording.lastModified)
                        }
                        val size = remember(recording.size) {
                            Formatter.formatShortFileSize(context, recording.size)
                        }

                        Preference(
                            onClick = { onOpen(recording) },
                            shapes = betterSegmentedShapes(
                                index = index,
                                count = state.recordings.size,
                            ),
                            title = {
                                Text(
                                    text = recording.name,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            summary = { Text(text = "$timestamp · $size") },
                        )
                    }
                }
                if (state.isRefreshing) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    )
                }
            }
        }
    }
}

@Composable
private fun CenteredMessage(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = onAction) {
                Text(text = actionLabel)
            }
        }
    }
}

@Composable
private fun RecordingDetailsContent(
    details: RecordingDetails,
    playbackState: RecordingsPlayer.State,
    onTogglePlayback: () -> Unit,
    onSeek: (Int) -> Unit,
    onRetryMetadata: () -> Unit,
    onRetryTranscript: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    PreferenceColumn(contentPadding = contentPadding) {
        item(key = "playback_header") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.recordings_playback_title)) },
            )
        }
        item(key = "playback") {
            PlaybackCard(
                state = playbackState,
                onTogglePlayback = onTogglePlayback,
                onSeek = onSeek,
            )
        }
        item(key = "metadata_header") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.recordings_metadata_title)) },
            )
        }
        item(key = "metadata") {
            SelectableTextSurface(
                state = details.metadata,
                monospace = true,
                emptyText = stringResource(R.string.recordings_metadata_missing),
                errorText = stringResource(R.string.recordings_metadata_failed),
                retryLabel = stringResource(R.string.recordings_retry),
                onRetry = onRetryMetadata,
            )
        }
        item(key = "transcript_header") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.recordings_transcript_title)) },
            )
        }
        item(key = "transcript") {
            SelectableTextSurface(
                state = details.transcript,
                monospace = false,
                emptyText = stringResource(R.string.recordings_transcript_missing),
                errorText = stringResource(R.string.recordings_transcript_failed),
                retryLabel = stringResource(R.string.recordings_retry),
                onRetry = onRetryTranscript,
            )
        }
    }
}

@Composable
private fun PlaybackCard(
    state: RecordingsPlayer.State,
    onTogglePlayback: () -> Unit,
    onSeek: (Int) -> Unit,
) {
    var dragPosition by remember(state.uri) { mutableStateOf<Float?>(null) }
    val duration = state.durationMs.coerceAtLeast(0)
    val sliderMax = duration.coerceAtLeast(1).toFloat()
    val displayedPosition = dragPosition?.toInt() ?: state.positionMs
    val sliderValue = displayedPosition.toFloat().coerceIn(0f, sliderMax)
    val canSeek = state.isPrepared && !state.failed && duration > 0
    val canToggle = state.uri != null && !state.failed && !state.isLoading

    Surface(
        modifier = Modifier
            .widthIn(max = PreferenceDefaults.MaxWidth)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(
                    onClick = onTogglePlayback,
                    enabled = canToggle,
                ) {
                    if (state.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = if (state.isPlaying) {
                                RecordingsIcons.Pause
                            } else {
                                RecordingsIcons.PlayArrow
                            },
                            contentDescription = stringResource(
                                if (state.isPlaying) {
                                    R.string.recordings_pause
                                } else {
                                    R.string.recordings_play
                                }
                            ),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(16.dp))
                Slider(
                    value = sliderValue,
                    onValueChange = { dragPosition = it },
                    onValueChangeFinished = {
                        val target = dragPosition
                        if (target != null) {
                            onSeek(target.toInt())
                            dragPosition = null
                        }
                    },
                    enabled = canSeek,
                    valueRange = 0f..sliderMax,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = stringResource(
                    R.string.recordings_playback_position,
                    formatDuration(displayedPosition),
                    formatDuration(duration),
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

@Composable
private fun SelectableTextSurface(
    state: RecordingTextState,
    monospace: Boolean,
    emptyText: String,
    errorText: String,
    retryLabel: String,
    onRetry: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .widthIn(max = PreferenceDefaults.MaxWidth)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        when (state) {
            RecordingTextState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            RecordingTextState.Empty -> {
                Text(
                    text = emptyText,
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RecordingTextState.Error -> {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = onRetry) {
                        Text(text = retryLabel)
                    }
                }
            }
            is RecordingTextState.Content -> {
                SelectionContainer {
                    Text(
                        text = state.text,
                        modifier = Modifier.padding(16.dp),
                        style = if (monospace) {
                            MaterialTheme.typography.bodySmall
                        } else {
                            MaterialTheme.typography.bodyMedium
                        },
                        fontFamily = if (monospace) {
                            FontFamily.Monospace
                        } else {
                            FontFamily.Default
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RenameRecordingDialog(
    recording: LibraryRecording,
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean) -> Unit,
) {
    val initialName = recordingStem(recording.name)
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    var includeCompanions by rememberSaveable(recording.uri.toString()) { mutableStateOf(false) }
    val trimmed = name.trim()
    val isError = trimmed.isEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.recordings_rename_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(text = stringResource(R.string.recordings_name_label)) },
                    singleLine = true,
                    isError = isError,
                    supportingText = if (isError) {
                        { Text(text = stringResource(R.string.recordings_name_required)) }
                    } else {
                        null
                    },
                )
                CompanionFilesChoice(recording, includeCompanions) {
                    includeCompanions = it
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(trimmed, includeCompanions) },
                enabled = !isError,
            ) {
                Text(text = stringResource(R.string.recordings_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.recordings_cancel))
            }
        },
    )
}

@Composable
private fun CompanionFilesChoice(
    recording: LibraryRecording,
    selected: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val stem = recordingStem(recording.name)
    val files = buildList {
        if (recording.metadataUri != null) add("$stem.json")
        if (recording.transcriptUri != null) add("$stem.transcript.txt")
    }
    if (files.isEmpty()) return

    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = selected, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = null)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(text = stringResource(R.string.recordings_include_companions))
            for (name in files) {
                Text(text = name, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DeleteRecordingDialog(
    recording: LibraryRecording,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    var includeCompanions by rememberSaveable(recording.uri.toString()) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.recordings_delete_title)) },
        text = {
            Column {
                Text(text = stringResource(R.string.recordings_delete_message, recording.name))
                CompanionFilesChoice(recording, includeCompanions) {
                    includeCompanions = it
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(includeCompanions) },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(text = stringResource(R.string.recordings_delete_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.recordings_cancel))
            }
        },
    )
}

private fun recordingStem(name: String): String {
    val index = name.lastIndexOf('.')
    return if (index > 0) name.substring(0, index) else name
}

private fun formatTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return "—"
    return try {
        DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(Locale.getDefault())
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(timestampMs))
    } catch (_: Exception) {
        timestampMs.toString()
    }
}

private fun formatDuration(ms: Int): String {
    val totalSeconds = ms.coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }
}
