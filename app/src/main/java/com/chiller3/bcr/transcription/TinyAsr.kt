/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException

/**
 * Native offline TinyASR transcription backed by the bundled Rust engine.
 *
 * Each instance owns its loaded model, so separate instances can transcribe different recordings in
 * parallel as long as each model has its own thread budget. A single recognition always uses exactly
 * one language code.
 */
class TinyAsr(
    modelDir: File,
    private val language: String,
    preferredThreads: Int = 0,
) : TranscriptionRecognizer {
    private val lock = Any()
    private var handle: Long

    init {
        if (!isAvailable()) {
            throw UnsupportedOperationException("TinyASR is not supported on this device")
        }
        val directory = modelDir.absoluteFile
        val asr = File(directory, ASR_FILE)
        val vad = File(directory, VAD_FILE)
        if (!asr.isFile || asr.length() <= 0L || !vad.isFile || vad.length() <= 0L) {
            throw IOException("TinyASR model files are missing in $directory")
        }
        val para = File(directory, PARA_FILE).takeIf { it.isFile && it.length() > 0L }
        val created = nativeCreate(asr.path, vad.path, para?.path, preferredThreads)
        if (created == 0L) {
            throw IOException("Failed to load TinyASR model from $directory")
        }
        handle = created
    }

    override fun transcribe(samples: FloatArray): String {
        synchronized(lock) {
            check(handle != 0L) { "TinyAsr is closed" }
            if (samples.isEmpty()) return ""
            val json = nativeTranscribe(handle, language, samples)
                ?: throw IOException("TinyASR transcription failed")
            return tinyAsrWordsToText(String(json, Charsets.UTF_8))
        }
    }

    override fun close() {
        synchronized(lock) {
            val current = handle
            if (current != 0L) {
                handle = 0L
                nativeDestroy(current)
            }
        }
    }

    companion object {
        const val ASR_FILE = "asr.tzf"
        const val VAD_FILE = "silero_vad.onnx"
        const val PARA_FILE = "tinypar.tpar"
        private const val LIBRARY_NAME = "bcr_tiny_asr"

        @Volatile
        private var libraryState = 0 // 0 = not tried, 1 = loaded, -1 = failed

        @Synchronized
        private fun ensureLibraryLoaded(): Boolean {
            when (libraryState) {
                1 -> return true
                -1 -> return false
            }
            return try {
                System.loadLibrary(LIBRARY_NAME)
                libraryState = 1
                true
            } catch (_: LinkageError) {
                libraryState = -1
                false
            }
        }

        fun isAvailable(): Boolean {
            if (!ensureLibraryLoaded()) return false
            return try {
                nativeAvailable()
            } catch (_: LinkageError) {
                false
            }
        }

        @JvmStatic
        private external fun nativeAvailable(): Boolean

        @JvmStatic
        private external fun nativeCreate(
            asrPath: String,
            vadPath: String,
            paraPath: String?,
            threads: Int,
        ): Long

        @JvmStatic
        private external fun nativeTranscribe(
            handle: Long,
            language: String,
            samples: FloatArray,
        ): ByteArray?

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}

internal fun tinyAsrWordsToText(jsonLines: String): String {
    if (jsonLines.isBlank()) return ""
    val json = Json { ignoreUnknownKeys = true }
    return buildString {
        for (line in jsonLines.lineSequence()) {
            if (line.isBlank()) continue
            val words = runCatching { json.parseToJsonElement(line).jsonArray }.getOrNull() ?: continue
            for (element in words) {
                val word = runCatching { element.jsonObject }.getOrNull() ?: continue
                val text = word["text"]?.jsonPrimitive?.contentOrNull ?: continue
                if (text.isEmpty()) continue
                val join = word["join"]?.jsonPrimitive?.booleanOrNull ?: false
                if (!join && isNotEmpty() && last() != '\n') {
                    append(' ')
                }
                append(text)
            }
        }
    }
}
