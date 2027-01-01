/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class RecordingsPlayer(
    private val context: Context,
    private val onError: () -> Unit,
) {
    data class State(
        val uri: Uri? = null,
        val isLoading: Boolean = false,
        val isPrepared: Boolean = false,
        val isPlaying: Boolean = false,
        val positionMs: Int = 0,
        val durationMs: Int = 0,
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var playWhenPrepared = false
    private var released = false

    private val progressRunnable = object : Runnable {
        override fun run() {
            val mp = player ?: return
            if (!_state.value.isPlaying) return
            val position = runCatching { mp.currentPosition }.getOrNull()
            val duration = runCatching { mp.duration }.getOrNull()
            if (position != null || duration != null) {
                _state.update { current ->
                    current.copy(
                        positionMs = position?.coerceAtLeast(0) ?: current.positionMs,
                        durationMs = duration?.takeIf { it >= 0 } ?: current.durationMs,
                    )
                }
            }
            handler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    fun load(uri: Uri) {
        if (released) return
        teardown()
        val mp = MediaPlayer()
        player = mp
        playWhenPrepared = false
        _state.value = State(uri = uri, isLoading = true)

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setOnPreparedListener { preparedMp ->
                if (player !== preparedMp) return@setOnPreparedListener
                try {
                    val duration = preparedMp.duration.coerceAtLeast(0)
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isPrepared = true,
                            durationMs = duration,
                        )
                    }
                    if (playWhenPrepared) {
                        playWhenPrepared = false
                        startInternal(preparedMp)
                    }
                } catch (e: Exception) {
                    handleError(preparedMp, e)
                }
            }
            mp.setOnCompletionListener { completedMp ->
                if (player !== completedMp) return@setOnCompletionListener
                handler.removeCallbacks(progressRunnable)
                _state.update { current ->
                    current.copy(
                        isPlaying = false,
                        positionMs = current.durationMs,
                    )
                }
            }
            mp.setOnErrorListener { failedMp, _, _ ->
                if (player === failedMp) {
                    handler.post {
                        if (player === failedMp) {
                            handleError(failedMp, null)
                        }
                    }
                }
                true
            }
            mp.setDataSource(context, uri)
            mp.prepareAsync()
        } catch (e: Exception) {
            handleError(mp, e)
        }
    }

    fun play() {
        if (released) return
        val mp = player ?: return
        if (!_state.value.isPrepared) {
            if (_state.value.isLoading) {
                playWhenPrepared = true
            }
            return
        }
        startInternal(mp)
    }

    private fun startInternal(mp: MediaPlayer) {
        if (player !== mp) return
        try {
            val current = _state.value
            if (current.durationMs > 0 && current.positionMs >= current.durationMs) {
                mp.seekTo(0)
                _state.update { it.copy(positionMs = 0) }
            }
            mp.start()
            _state.update { it.copy(isPlaying = true, failed = false) }
            handler.removeCallbacks(progressRunnable)
            handler.post(progressRunnable)
        } catch (e: Exception) {
            handleError(mp, e)
        }
    }

    fun pause() {
        val mp = player
        if (mp == null) {
            playWhenPrepared = false
            return
        }
        if (!_state.value.isPrepared) {
            playWhenPrepared = false
            return
        }
        try {
            if (mp.isPlaying) {
                mp.pause()
            }
            handler.removeCallbacks(progressRunnable)
            val position = runCatching { mp.currentPosition }.getOrNull()
            _state.update { current ->
                current.copy(
                    isPlaying = false,
                    positionMs = position?.coerceAtLeast(0) ?: current.positionMs,
                )
            }
        } catch (e: Exception) {
            handleError(mp, e)
        }
    }

    fun seekTo(positionMs: Int) {
        val mp = player ?: return
        if (!_state.value.isPrepared) return
        val duration = _state.value.durationMs
        val target = if (duration > 0) {
            positionMs.coerceIn(0, duration)
        } else {
            positionMs.coerceAtLeast(0)
        }
        try {
            mp.seekTo(target)
            _state.update { it.copy(positionMs = target) }
        } catch (e: Exception) {
            handleError(mp, e)
        }
    }

    fun reset() {
        teardown()
        _state.value = State()
    }

    fun release() {
        released = true
        reset()
    }

    private fun handleError(mp: MediaPlayer, error: Exception?) {
        if (player !== mp) return
        if (error != null) {
            Log.w(TAG, "MediaPlayer error (${error.javaClass.simpleName})")
        } else {
            Log.w(TAG, "MediaPlayer reported an error")
        }
        teardown()
        _state.update {
            State(uri = it.uri, failed = true)
        }
        onError()
    }

    private fun teardown() {
        handler.removeCallbacks(progressRunnable)
        playWhenPrepared = false
        val mp = player
        player = null
        if (mp != null) {
            try {
                mp.setOnPreparedListener(null)
                mp.setOnCompletionListener(null)
                mp.setOnErrorListener(null)
                mp.setOnInfoListener(null)
                mp.release()
            } catch (e: Exception) {
                Log.w(TAG, "Could not release MediaPlayer", e)
            }
        }
    }

    companion object {
        private const val TAG = "RecordingsPlayer"
        private const val PROGRESS_INTERVAL_MS = 250L
    }
}
