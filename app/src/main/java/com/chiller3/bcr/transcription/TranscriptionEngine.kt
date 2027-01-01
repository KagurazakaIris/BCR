/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

enum class TranscriptionEngine(val prefValue: String) {
    QWEN("qwen"),
    TINYASR("tinyasr"),
    ;

    companion object {
        fun fromPref(value: String?): TranscriptionEngine =
            entries.firstOrNull { it.prefValue == value } ?: QWEN
    }
}

/** A loaded offline transcription engine. */
interface TranscriptionRecognizer : AutoCloseable {
    fun transcribe(samples: FloatArray): String
}

/**
 * The currently selected model and language.
 *
 * For [TranscriptionEngine.QWEN], [language] is the engine's forced language name, or null for
 * automatic language detection. For [TranscriptionEngine.TINYASR], [language] is the TinyASR
 * language code and is never null.
 */
data class SelectedTranscriptionModel(
    val engine: TranscriptionEngine,
    val language: String?,
) {
    val checkpointKey: String
        get() = when (engine) {
            TranscriptionEngine.QWEN ->
                "qwen:${QwenAsr.MODEL_REVISION}:${language ?: "auto"}"
            TranscriptionEngine.TINYASR -> {
                val pack = language?.let(TinyAsrModels::packForLanguage)
                "tinyasr:${TinyAsrModels.REVISION}:${pack?.sha256?.take(16)}:${language ?: "auto"}"
            }
        }
}
