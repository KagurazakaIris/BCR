/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.content.ClipData
import android.content.Intent
import android.content.res.Resources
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
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import com.chiller3.bcr.settings.SettingsActivity
import com.chiller3.bcr.transcription.TranscriptionTasksActivity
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
import kotlin.math.roundToLong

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
    val isSelectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val selectedUris by viewModel.selectedUris.collectAsStateWithLifecycle()
    val isTranscribing by viewModel.isTranscribing.collectAsStateWithLifecycle()
    val pendingTranscription by viewModel.pendingTranscription.collectAsStateWithLifecycle()
    val visibleRecordings = listState.visibleRecordings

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

    LaunchedEffect(viewModel, snackbarHostState, context) {
        viewModel.alerts.collect { pendingAlerts ->
            val alert = pendingAlerts.firstOrNull() ?: return@collect
            val message = when (alert.kind) {
                RecordingsAlert.Kind.REFRESH_FAILED ->
                    resources.getString(R.string.recordings_refresh_failed)
                RecordingsAlert.Kind.RENAME_FAILED ->
                    resources.getString(R.string.recordings_rename_failed)
                RecordingsAlert.Kind.TRANSCRIPTION_PENDING ->
                    resources.getString(R.string.recordings_rename_transcription_pending)
                RecordingsAlert.Kind.TRANSCRIPTION_RESULT ->
                    transcriptionResultMessage(resources, alert)
                RecordingsAlert.Kind.DELETE_FAILED ->
                    resources.getString(R.string.recordings_delete_failed)
                RecordingsAlert.Kind.PLAYBACK_FAILED ->
                    resources.getString(R.string.recordings_playback_failed)
            }
            val isUnavailable = alert.kind == RecordingsAlert.Kind.TRANSCRIPTION_RESULT &&
                alert.unavailable
            val canViewProgress = alert.kind == RecordingsAlert.Kind.TRANSCRIPTION_RESULT &&
                !alert.unavailable && alert.queued > 0
            val actionLabel = when {
                isUnavailable -> resources.getString(R.string.recordings_open_settings)
                canViewProgress -> resources.getString(R.string.recordings_view_progress)
                else -> null
            }
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                withDismissAction = true,
            )
            viewModel.acknowledgeAlert(alert.id)
            if (result == SnackbarResult.ActionPerformed) {
                when {
                    isUnavailable -> context.startActivity(
                        Intent(context, SettingsActivity::class.java)
                    )
                    canViewProgress -> context.startActivity(
                        Intent(context, TranscriptionTasksActivity::class.java)
                    )
                }
            }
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

    BackHandler(enabled = details != null || isSelectionMode) {
        if (details != null) {
            viewModel.closeRecording()
        } else {
            viewModel.exitSelectionMode()
        }
    }

    val detailsMetadataInfo = remember(details?.recording?.callInfo) {
        details?.recording?.callInfo?.toDisplayInfo()
    }
    val listAllSelected = visibleRecordings.isNotEmpty() &&
        selectedUris.size == visibleRecordings.size &&
        visibleRecordings.all { it.uri.toString() in selectedUris }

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
            val title = when {
                details != null -> recordingTitle(
                    context = context,
                    info = detailsMetadataInfo,
                    fallback = details.recording.name,
                )
                isSelectionMode -> resources.getString(
                    R.string.recordings_selected_count,
                    selectedUris.size,
                )
                else -> stringResource(R.string.recordings_title)
            }
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        onBack = {
            when {
                details != null -> viewModel.closeRecording()
                isSelectionMode -> viewModel.exitSelectionMode()
                else -> onBack()
            }
        },
        snackbarHostState = snackbarHostState,
        actions = {
            if (details == null) {
                if (isSelectionMode) {
                    TextButton(
                        onClick = viewModel::toggleSelectAll,
                        enabled = !isChanging && !isTranscribing && !listState.isSearching &&
                            !listState.isRefreshing && visibleRecordings.isNotEmpty(),
                    ) {
                        Text(
                            text = stringResource(
                                if (listAllSelected) {
                                    R.string.recordings_clear_all
                                } else {
                                    R.string.recordings_select_all
                                }
                            )
                        )
                    }
                    TextButton(
                        onClick = viewModel::transcribeSelected,
                        enabled = !isChanging && !isTranscribing && !listState.isSearching &&
                            !listState.isRefreshing && selectedUris.isNotEmpty(),
                    ) {
                        Text(
                            text = stringResource(
                                if (isTranscribing) {
                                    R.string.recordings_transcribing
                                } else {
                                    R.string.recordings_transcribe
                                }
                            )
                        )
                    }
                } else {
                    TextButton(
                        onClick = {
                            context.startActivity(
                                Intent(context, TranscriptionTasksActivity::class.java)
                            )
                        },
                    ) {
                        Text(text = stringResource(R.string.recordings_transcription_tasks))
                    }
                    if (visibleRecordings.isNotEmpty()) {
                        TextButton(
                            onClick = viewModel::enterSelectionMode,
                            enabled = !isChanging && !isTranscribing && !listState.isSearching &&
                                !listState.isRefreshing,
                        ) {
                            Text(text = stringResource(R.string.recordings_select))
                        }
                    }
                    IconButton(
                        onClick = { viewModel.refresh() },
                        enabled = !isChanging && !listState.isLoading && !listState.isRefreshing,
                    ) {
                        Icon(
                            imageVector = RecordingsIcons.Refresh,
                            contentDescription = stringResource(R.string.recordings_refresh),
                        )
                    }
                }
            } else {
                val recording = details.recording
                IconButton(
                    onClick = viewModel::refresh,
                    enabled = !isChanging && !listState.isRefreshing,
                ) {
                    Icon(
                        imageVector = RecordingsIcons.Refresh,
                        contentDescription = stringResource(R.string.recordings_refresh),
                    )
                }
                IconButton(onClick = { shareRecording(recording) }, enabled = !isChanging) {
                    Icon(
                        imageVector = RecordingsIcons.Share,
                        contentDescription = stringResource(R.string.recordings_share),
                    )
                }
                IconButton(onClick = { showMenu = true }, enabled = !isChanging && !isTranscribing) {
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
                        text = {
                            Text(
                                text = stringResource(
                                    if (isTranscribing) {
                                        R.string.recordings_transcribing
                                    } else {
                                        R.string.recordings_transcribe_recording
                                    }
                                )
                            )
                        },
                        onClick = {
                            showMenu = false
                            viewModel.transcribeRecording(recording)
                        },
                        enabled = !isChanging && !isTranscribing,
                    )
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
                selectionMode = isSelectionMode,
                selectedUris = selectedUris,
                enabled = !isChanging && !isTranscribing && !listState.isSearching &&
                    !listState.isRefreshing,
                onOpen = viewModel::openRecording,
                onToggleSelection = viewModel::toggleSelection,
                onEnterSelection = viewModel::enterSelectionMode,
                onRetry = viewModel::refresh,
                onQueryChange = viewModel::setSearchQuery,
                contentPadding = params.contentPadding,
            )
        } else {
            RecordingDetailsContent(
                details = details,
                playbackState = playbackState,
                onTogglePlayback = viewModel::togglePlayback,
                onSeek = viewModel::seekPlayback,
                onRetryTranscript = viewModel::retryTranscript,
                onRefresh = viewModel::refresh,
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

    pendingTranscription?.let { pending ->
        OverwriteTranscriptionDialog(
            existingCount = pending.existingCount,
            onOverwrite = { viewModel.resolvePendingTranscription(overwriteExisting = true) },
            onSkipExisting = { viewModel.resolvePendingTranscription(overwriteExisting = false) },
            onDismiss = viewModel::dismissPendingTranscription,
        )
    }
}

@Composable
private fun OverwriteTranscriptionDialog(
    existingCount: Int,
    onOverwrite: () -> Unit,
    onSkipExisting: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.recordings_overwrite_title)) },
        text = {
            Text(text = stringResource(R.string.recordings_overwrite_message, existingCount))
        },
        confirmButton = {
            TextButton(onClick = onOverwrite) {
                Text(text = stringResource(R.string.recordings_overwrite_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onSkipExisting) {
                Text(text = stringResource(R.string.recordings_overwrite_skip))
            }
        },
    )
}

@Composable
private fun RecordingsListContent(
    state: RecordingsListState,
    selectionMode: Boolean,
    selectedUris: Set<String>,
    enabled: Boolean,
    onOpen: (LibraryRecording) -> Unit,
    onToggleSelection: (LibraryRecording) -> Unit,
    onEnterSelection: () -> Unit,
    onRetry: () -> Unit,
    onQueryChange: (String) -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val selectLabel = stringResource(R.string.recordings_select)
    val visibleRecordings = state.visibleRecordings

    Column(modifier = Modifier.fillMaxSize()) {
        if (state.recordings.isNotEmpty() || state.query.isNotEmpty()) {
            RecordingsSearchField(
                query = state.query,
                onQueryChange = onQueryChange,
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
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
                state.isSearching && visibleRecordings.isEmpty() -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    )
                }
                visibleRecordings.isEmpty() && state.isRefreshing -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    )
                }
                visibleRecordings.isEmpty() -> {
                    CenteredMessage(message = stringResource(R.string.recordings_search_no_results))
                }
                else -> {
                    PreferenceColumn(contentPadding = contentPadding) {
                        itemsIndexed(
                            items = visibleRecordings,
                            key = { _, recording -> recording.uri.toString() },
                        ) { index, recording ->
                            val displayInfo = remember(
                                recording.uri,
                                recording.callInfo,
                                recording.lastModified,
                                recording.size,
                                resources,
                                context,
                            ) {
                                recordingListDisplay(
                                    recording = recording,
                                    context = context,
                                    resources = resources,
                                )
                            }
                            val isSelected = recording.uri.toString() in selectedUris
                            val rowTitle = displayInfo.title
                            val rowSummary = displayInfo.summary

                            Preference(
                                onClick = {
                                    if (selectionMode) {
                                        onToggleSelection(recording)
                                    } else {
                                        onOpen(recording)
                                    }
                                },
                                shapes = betterSegmentedShapes(
                                    index = index,
                                    count = visibleRecordings.size,
                                ),
                                enabled = enabled,
                                onLongClick = if (selectionMode) {
                                    null
                                } else {
                                    {
                                        onEnterSelection()
                                        onToggleSelection(recording)
                                    }
                                },
                                onLongClickLabel = selectLabel,
                                modifier = if (selectionMode) {
                                    Modifier.semantics { role = Role.Checkbox }
                                } else {
                                    Modifier
                                },
                                title = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        if (selectionMode) {
                                            Checkbox(
                                                checked = isSelected,
                                                onCheckedChange = null,
                                                enabled = enabled,
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = rowTitle,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (rowSummary.isNotEmpty()) {
                                                Text(
                                                    text = rowSummary,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                    if (state.isRefreshing || state.isSearching) {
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
}

@Composable
private fun RecordingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = PreferenceDefaults.HorizontalPadding,
                vertical = 8.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .widthIn(max = PreferenceDefaults.MaxWidth)
                .fillMaxWidth(),
            singleLine = true,
            label = { Text(text = stringResource(R.string.recordings_search)) },
            leadingIcon = {
                Icon(
                    imageVector = RecordingsIcons.Search,
                    contentDescription = null,
                )
            },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Close,
                            contentDescription = stringResource(R.string.recordings_search_clear),
                        )
                    }
                }
            } else {
                null
            },
        )
    }
}

private data class RecordingListDisplay(
    val title: String,
    val summary: String,
)

private fun recordingTitle(
    context: android.content.Context,
    info: RecordingDisplayInfo?,
    fallback: String,
): String = info?.name ?: formatPhoneNumber(context, info?.phoneNumber) ?: fallback

private fun recordingListDisplay(
    recording: LibraryRecording,
    context: android.content.Context,
    resources: Resources,
): RecordingListDisplay {
    val info = recording.callInfo?.toDisplayInfo()
    val formattedPhone = formatPhoneNumber(context, info?.phoneNumber)
    val title = info?.name ?: formattedPhone ?: recording.name
    val summaryParts = ArrayList<String>()
    val dateTimestamp = info?.timestampMs ?: recording.lastModified
    if (dateTimestamp > 0L) {
        summaryParts.add(formatTimestamp(dateTimestamp))
    }
    info?.direction?.let { direction ->
        summaryParts.add(directionLabel(resources, direction))
    }
    info?.durationSeconds?.let { seconds ->
        summaryParts.add(formatDurationSeconds(seconds))
    }
    if (info?.name != null && formattedPhone != null) {
        summaryParts.add(formattedPhone)
    }
    if (info == null || !info.hasUsefulInfo) {
        summaryParts.add(Formatter.formatShortFileSize(context, recording.size))
    }
    return RecordingListDisplay(
        title = title,
        summary = summaryParts.joinToString(" · "),
    )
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
    onRetryTranscript: () -> Unit,
    onRefresh: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    var selectedTab by rememberSaveable(details.recording.uri.toString()) {
        mutableStateOf(0)
    }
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
        item(key = "details_tabs") {
            Surface(
                modifier = Modifier
                    .widthIn(max = PreferenceDefaults.MaxWidth)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceBright,
            ) {
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.surfaceBright,
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = {
                            Text(text = stringResource(R.string.recordings_metadata_title))
                        },
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = {
                            selectedTab = 1
                            onRefresh()
                        },
                        text = {
                            Text(text = stringResource(R.string.recordings_transcript_title))
                        },
                    )
                }
            }
        }
        when (selectedTab) {
            0 -> item(key = "metadata") {
                MetadataSurface(recording = details.recording)
            }
            else -> item(key = "transcript") {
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
private fun MetadataSurface(recording: LibraryRecording) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val info = remember(recording.callInfo) { recording.callInfo?.toDisplayInfo() }
    val phone = formatPhoneNumber(context, info?.phoneNumber)
    Surface(
        modifier = Modifier
            .widthIn(max = PreferenceDefaults.MaxWidth)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (info == null) {
                Text(
                    text = stringResource(
                        if (recording.metadataUri == null) {
                            R.string.recordings_metadata_missing
                        } else {
                            R.string.recordings_metadata_invalid
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val contactName = info?.name
            if (info != null) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (contactName != null) {
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_contact),
                                value = contactName,
                            )
                        }
                        if (phone != null) {
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_phone),
                                value = phone,
                            )
                        }
                        info.timestampMs?.let { timestamp ->
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_date),
                                value = formatTimestamp(timestamp),
                            )
                        }
                        info.direction?.let { direction ->
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_direction),
                                value = directionLabel(resources, direction),
                            )
                        }
                        info.durationSeconds?.let { seconds ->
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_duration),
                                value = formatDurationSeconds(seconds),
                            )
                        }
                        recording.callInfo?.format?.let { format ->
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_format),
                                value = format,
                            )
                        }
                        recording.callInfo?.simSlot?.takeIf { it > 0 }?.let { slot ->
                            MetadataRow(
                                label = stringResource(R.string.recordings_metadata_sim),
                                value = slot.toString(),
                            )
                        }
                    }
                }
            }
            SelectionContainer {
                MetadataRow(
                    label = stringResource(R.string.recordings_file_label),
                    value = recording.name,
                )
            }
        }
    }
}

@Composable
private fun MetadataRow(
    label: String,
    value: String,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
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

private fun directionLabel(resources: Resources, direction: String): String = resources.getString(
    when (direction) {
        "in" -> R.string.recordings_direction_in
        "out" -> R.string.recordings_direction_out
        "conference" -> R.string.recordings_direction_conference
        else -> R.string.recordings_direction_unknown
    }
)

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

private fun transcriptionResultMessage(resources: Resources, alert: RecordingsAlert): String {
    if (alert.unavailable) {
        return resources.getString(R.string.recordings_transcription_unavailable)
    }
    val parts = ArrayList<String>()
    if (alert.queued > 0) {
        parts.add(resources.getString(R.string.recordings_transcription_queued, alert.queued))
    }
    if (alert.skipped > 0) {
        parts.add(resources.getString(R.string.recordings_transcription_skipped, alert.skipped))
    }
    if (alert.failed > 0) {
        parts.add(resources.getString(R.string.recordings_transcription_failed_count, alert.failed))
    }
    return if (parts.isEmpty()) {
        resources.getString(R.string.recordings_transcription_failed)
    } else {
        parts.joinToString(" · ")
    }
}

private fun formatDuration(ms: Int): String =
    formatDurationTotalSeconds(ms.coerceAtLeast(0) / 1000L)

private fun formatDurationSeconds(seconds: Double): String {
    if (!seconds.isFinite() || seconds < 0.0) return "—"
    return formatDurationTotalSeconds(seconds.roundToLong())
}

private fun formatDurationTotalSeconds(totalSeconds: Long): String {
    val safeSeconds = totalSeconds.coerceAtLeast(0L)
    val hours = safeSeconds / 3600
    val minutes = (safeSeconds % 3600) / 60
    val secs = safeSeconds % 60
    return if (hours > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, secs)
    }
}
