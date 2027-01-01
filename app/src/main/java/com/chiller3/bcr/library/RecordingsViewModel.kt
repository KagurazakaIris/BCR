/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface RecordingTextState {
    data object Loading : RecordingTextState
    data object Empty : RecordingTextState
    data class Content(val text: String) : RecordingTextState
    data object Error : RecordingTextState
}

internal data class RecordingDetails(
    val recording: LibraryRecording,
    val metadata: RecordingTextState = RecordingTextState.Loading,
    val transcript: RecordingTextState = RecordingTextState.Loading,
)

internal data class RecordingsListState(
    val recordings: List<LibraryRecording> = emptyList(),
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val hasLoaded: Boolean = false,
    val loadFailed: Boolean = false,
)

internal data class RecordingsAlert(
    val id: Long,
    val kind: Kind,
) {
    enum class Kind {
        REFRESH_FAILED,
        RENAME_FAILED,
        TRANSCRIPTION_PENDING,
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

    private val player = RecordingsPlayer(application) {
        emitAlert(RecordingsAlert.Kind.PLAYBACK_FAILED)
    }
    val playbackState: StateFlow<RecordingsPlayer.State> = player.state

    private var listJob: Job? = null
    private var metadataJob: Job? = null
    private var transcriptJob: Job? = null
    private var nextAlertId = 0L

    private val newestFirst = compareByDescending<LibraryRecording> { it.lastModified }
        .thenBy { it.name }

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
                val recordings = repository.list().sortedWith(newestFirst)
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

    private fun syncSelectedWithList(recordings: List<LibraryRecording>) {
        val currentDetails = _details.value ?: return
        val oldRecording = currentDetails.recording
        val updated = recordings.firstOrNull { it.uri == oldRecording.uri }
        if (updated == null) {
            closeRecording()
            return
        }
        if (updated != oldRecording) {
            val metadataChanged = updated.metadataUri != oldRecording.metadataUri
            val transcriptChanged = updated.transcriptUri != oldRecording.transcriptUri
            _details.update { details ->
                if (details?.recording?.uri == updated.uri) {
                    details.copy(recording = updated)
                } else {
                    details
                }
            }
            if (metadataChanged) {
                loadMetadata(updated)
            }
            if (transcriptChanged) {
                loadTranscript(updated)
            }
        }
    }

    fun openRecording(recording: LibraryRecording) {
        if (_details.value?.recording == recording) return
        metadataJob?.cancel()
        transcriptJob?.cancel()
        _details.value = RecordingDetails(recording)
        player.load(recording.uri)
        loadMetadata(recording)
        loadTranscript(recording)
    }

    fun closeRecording() {
        metadataJob?.cancel()
        transcriptJob?.cancel()
        metadataJob = null
        transcriptJob = null
        player.reset()
        _details.value = null
    }

    fun retryMetadata() {
        _details.value?.recording?.let(::loadMetadata)
    }

    fun retryTranscript() {
        _details.value?.recording?.let(::loadTranscript)
    }

    private fun loadMetadata(recording: LibraryRecording) {
        metadataJob?.cancel()
        val uri = recording.metadataUri
        if (uri == null) {
            updateDetails(recording.uri) { it.copy(metadata = RecordingTextState.Empty) }
            return
        }
        updateDetails(recording.uri) { it.copy(metadata = RecordingTextState.Loading) }
        metadataJob = viewModelScope.launch {
            try {
                val text = repository.readText(uri)
                updateDetails(recording.uri) {
                    it.copy(
                        metadata = if (text.isBlank()) {
                            RecordingTextState.Empty
                        } else {
                            RecordingTextState.Content(text)
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateDetails(recording.uri) { it.copy(metadata = RecordingTextState.Error) }
            }
        }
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
                        .sortedWith(newestFirst)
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
        if (_isChanging.value) return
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

    private fun emitAlert(kind: RecordingsAlert.Kind) {
        val alert = RecordingsAlert(nextAlertId++, kind)
        _alerts.update { it + alert }
    }

    override fun onCleared() {
        player.release()
        super.onCleared()
    }
}
