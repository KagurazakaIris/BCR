/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.transcription.ManualTranscriptionResult
import com.chiller3.bcr.transcription.TranscriptionJobService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface RecordingTextState {
    data object Loading : RecordingTextState
    data object Empty : RecordingTextState
    data class Content(val text: String) : RecordingTextState
    data object Error : RecordingTextState
}

internal data class RecordingDetails(
    val recording: LibraryRecording,
    val transcript: RecordingTextState = RecordingTextState.Loading,
)

internal data class RecordingsListState(
    val recordings: List<LibraryRecording> = emptyList(),
    val query: String = "",
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val hasLoaded: Boolean = false,
    val loadFailed: Boolean = false,
)

internal val RecordingsListState.visibleRecordings: List<LibraryRecording>
    get() = filterRecordingsBySearch(recordings, query)

internal data class RecordingsAlert(
    val id: Long,
    val kind: Kind,
    val queued: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val unavailable: Boolean = false,
) {
    enum class Kind {
        REFRESH_FAILED,
        RENAME_FAILED,
        TRANSCRIPTION_PENDING,
        TRANSCRIPTION_RESULT,
        DELETE_FAILED,
        PLAYBACK_FAILED,
    }
}

internal class RecordingsViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = RecordingsRepository(application)

    private val _listState = MutableStateFlow(RecordingsListState())
    val listState: StateFlow<RecordingsListState> = _listState.asStateFlow()

    private val _details = MutableStateFlow<RecordingDetails?>(null)
    val details: StateFlow<RecordingDetails?> = _details.asStateFlow()

    private val _alerts = MutableStateFlow(emptyList<RecordingsAlert>())
    val alerts: StateFlow<List<RecordingsAlert>> = _alerts.asStateFlow()

    private val _isChanging = MutableStateFlow(false)
    val isChanging: StateFlow<Boolean> = _isChanging.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _selectedUris = MutableStateFlow<Set<String>>(emptySet())
    val selectedUris: StateFlow<Set<String>> = _selectedUris.asStateFlow()

    private val _isTranscribing = MutableStateFlow(false)
    val isTranscribing: StateFlow<Boolean> = _isTranscribing.asStateFlow()

    private val player = RecordingsPlayer(application) {
        emitAlert(RecordingsAlert.Kind.PLAYBACK_FAILED)
    }
    val playbackState: StateFlow<RecordingsPlayer.State> = player.state

    private var listJob: Job? = null
    private var transcriptJob: Job? = null
    private var nextAlertId = 0L

    init {
        refresh()
    }

    fun refresh() {
        if (_isChanging.value || listJob?.isActive == true) return
        val hasExistingItems = _listState.value.recordings.isNotEmpty()
        _listState.update {
            it.copy(
                isLoading = !hasExistingItems,
                isRefreshing = hasExistingItems,
                loadFailed = false,
            )
        }

        listJob = viewModelScope.launch {
            try {
                val recordings = repository.list()
                _listState.update { state ->
                    state.copy(
                        recordings = recordings,
                        isLoading = false,
                        isRefreshing = false,
                        hasLoaded = true,
                        loadFailed = false,
                    )
                }
                syncSelectedWithList(recordings)
                syncSelectionWithVisible()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _listState.update { state ->
                    state.copy(
                        isLoading = false,
                        isRefreshing = false,
                        hasLoaded = true,
                        loadFailed = true,
                    )
                }
                if (_listState.value.recordings.isNotEmpty()) {
                    emitAlert(RecordingsAlert.Kind.REFRESH_FAILED)
                }
            }
        }
    }

    private fun syncSelectionWithVisible() {
        val availableUris = _listState.value.visibleRecordings
            .mapTo(HashSet()) { it.uri.toString() }
        _selectedUris.update { selected -> selected.intersect(availableUris) }
        if (_isSelectionMode.value && availableUris.isEmpty()) {
            _isSelectionMode.value = false
        }
    }

    fun setSearchQuery(query: String) {
        if (_listState.value.query == query) return
        _listState.update { it.copy(query = query) }
        syncSelectionWithVisible()
    }

    private fun syncSelectedWithList(recordings: List<LibraryRecording>) {
        val currentDetails = _details.value ?: return
        val oldRecording = currentDetails.recording
        val updated = recordings.firstOrNull { it.uri == oldRecording.uri }
        if (updated == null) {
            closeRecording()
            return
        }
        if (updated != oldRecording) {
            val transcriptChanged = updated.transcriptUri != oldRecording.transcriptUri
            _details.update { details ->
                if (details?.recording?.uri == updated.uri) {
                    details.copy(recording = updated)
                } else {
                    details
                }
            }
            if (transcriptChanged) {
                loadTranscript(updated)
            }
        }
    }

    fun openRecording(recording: LibraryRecording) {
        if (_isSelectionMode.value) return
        if (_details.value?.recording == recording) return
        transcriptJob?.cancel()
        _details.value = RecordingDetails(recording)
        player.load(recording.uri)
        loadTranscript(recording)
    }

    fun enterSelectionMode() {
        if (_listState.value.visibleRecordings.isEmpty() || _isChanging.value) return
        _isSelectionMode.value = true
    }

    fun exitSelectionMode() {
        _isSelectionMode.value = false
        _selectedUris.value = emptySet()
    }

    fun toggleSelection(recording: LibraryRecording) {
        if (_isChanging.value) return
        val key = recording.uri.toString()
        if (_listState.value.visibleRecordings.none { it.uri.toString() == key }) return
        _selectedUris.update { selected ->
            if (key in selected) selected - key else selected + key
        }
    }

    fun toggleSelectAll() {
        if (_isChanging.value) return
        val visibleUris = _listState.value.visibleRecordings
            .mapTo(HashSet()) { it.uri.toString() }
        if (visibleUris.isEmpty()) return
        _selectedUris.update { selected ->
            if (selected.containsAll(visibleUris)) emptySet() else visibleUris
        }
    }

    fun transcribeRecording(recording: LibraryRecording) {
        transcribe(listOf(recording), fromSelection = false)
    }

    fun transcribeSelected() {
        val selected = _selectedUris.value
        if (selected.isEmpty()) return
        val recordings = _listState.value.visibleRecordings
            .filter { it.uri.toString() in selected }
        if (recordings.isEmpty()) return
        transcribe(recordings, fromSelection = true)
    }

    private fun transcribe(recordings: List<LibraryRecording>, fromSelection: Boolean) {
        if (_isChanging.value || _isTranscribing.value || recordings.isEmpty()) return
        _isTranscribing.value = true
        viewModelScope.launch {
            val result = try {
                val files = recordings.map(::toOutputFile)
                withContext(Dispatchers.IO) {
                    TranscriptionJobService.enqueueManual(getApplication<Application>(), files)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not enqueue manual transcription (${e.javaClass.simpleName})")
                ManualTranscriptionResult(
                    queued = 0,
                    skipped = 0,
                    failed = recordings.size,
                    unavailable = false,
                )
            } finally {
                _isTranscribing.value = false
            }

            if (result.unavailable) {
                emitAlert(
                    RecordingsAlert.Kind.TRANSCRIPTION_RESULT,
                    unavailable = true,
                )
            } else {
                emitAlert(
                    RecordingsAlert.Kind.TRANSCRIPTION_RESULT,
                    queued = result.queued,
                    skipped = result.skipped,
                    failed = result.failed,
                )
            }

            if (fromSelection && result.queued > 0) {
                exitSelectionMode()
            }
            refresh()
        }
    }

    private fun toOutputFile(recording: LibraryRecording): OutputFile {
        val path = recording.relativePath.takeIf { it.isNotBlank() } ?: recording.name
        return OutputFile(
            uri = recording.uri,
            redacted = "<recording>",
            path = path,
            moveError = null,
            mimeType = recording.mimeType,
        )
    }

    fun closeRecording() {
        transcriptJob?.cancel()
        transcriptJob = null
        player.reset()
        _details.value = null
    }

    fun retryTranscript() {
        _details.value?.recording?.let(::loadTranscript)
    }

    private fun loadTranscript(recording: LibraryRecording) {
        transcriptJob?.cancel()
        val uri = recording.transcriptUri
        if (uri == null) {
            updateDetails(recording.uri) { it.copy(transcript = RecordingTextState.Empty) }
            return
        }
        updateDetails(recording.uri) { it.copy(transcript = RecordingTextState.Loading) }
        transcriptJob = viewModelScope.launch {
            try {
                val text = repository.readText(uri)
                updateDetails(recording.uri) {
                    it.copy(
                        transcript = if (text.isBlank()) {
                            RecordingTextState.Empty
                        } else {
                            RecordingTextState.Content(text)
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateDetails(recording.uri) { it.copy(transcript = RecordingTextState.Error) }
            }
        }
    }

    private fun updateDetails(uri: Uri, transform: (RecordingDetails) -> RecordingDetails) {
        _details.update { details ->
            if (details != null && details.recording.uri == uri) {
                transform(details)
            } else {
                details
            }
        }
    }

    fun renameSelected(newName: String, includeCompanions: Boolean) {
        val recording = _details.value?.recording ?: return
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return

        changeRecording(RecordingsAlert.Kind.RENAME_FAILED) {
            val updated = repository.rename(recording, trimmed, includeCompanions)
            _listState.update { state ->
                state.copy(
                    recordings = state.recordings
                        .map { if (it.uri == recording.uri) updated else it }
                )
            }
            if (_details.value?.recording?.uri == recording.uri && updated != recording) {
                openRecording(updated)
            }
        }
    }

    fun deleteSelected(includeCompanions: Boolean) {
        val recording = _details.value?.recording ?: return
        changeRecording(RecordingsAlert.Kind.DELETE_FAILED) {
            pausePlayback()
            repository.delete(recording, includeCompanions)
            _listState.update { state ->
                state.copy(recordings = state.recordings.filterNot { it.uri == recording.uri })
            }
            if (_details.value?.recording?.uri == recording.uri) {
                closeRecording()
            }
        }
    }

    private fun changeRecording(failure: RecordingsAlert.Kind, change: suspend () -> Unit) {
        if (_isChanging.value || _isTranscribing.value) return
        _isChanging.value = true
        listJob?.cancel()
        listJob = null
        viewModelScope.launch {
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (_: RecordingTranscriptionPendingException) {
                emitAlert(RecordingsAlert.Kind.TRANSCRIPTION_PENDING)
            } catch (_: Exception) {
                emitAlert(failure)
            } finally {
                _isChanging.value = false
                refresh()
            }
        }
    }

    fun togglePlayback() {
        if (playbackState.value.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    fun pausePlayback() {
        player.pause()
    }

    fun seekPlayback(positionMs: Int) {
        player.seekTo(positionMs)
    }

    fun acknowledgeAlert(id: Long) {
        _alerts.update { alerts -> alerts.filterNot { it.id == id } }
    }

    private fun emitAlert(
        kind: RecordingsAlert.Kind,
        queued: Int = 0,
        skipped: Int = 0,
        failed: Int = 0,
        unavailable: Boolean = false,
    ) {
        val alert = RecordingsAlert(
            id = nextAlertId++,
            kind = kind,
            queued = queued,
            skipped = skipped,
            failed = failed,
            unavailable = unavailable,
        )
        _alerts.update { it + alert }
    }

    override fun onCleared() {
        player.release()
        super.onCleared()
    }

    companion object {
        private const val TAG = "RecordingsViewModel"
    }
}
