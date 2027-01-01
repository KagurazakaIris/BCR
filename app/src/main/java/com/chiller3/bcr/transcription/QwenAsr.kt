/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import java.io.File
import java.io.IOException

/**
 * Native offline Qwen3-ASR-0.6B transcription using the bundled C engine.
 *
 * Only arm64-v8a and x86_64 include the inference engine. Other ABIs load a
 * small stub library and report [isAvailable] as false so the rest of the app
 * remains usable.
 *
 * Instances are safe to use from multiple threads, but calls are serialized
 * because the underlying engine has process-wide scratch/thread state.
 */
class QwenAsr(
    modelDir: File,
    language: String? = null,
) : TranscriptionRecognizer {
    private val lock = Any()
    private var handle: Long

    init {
        if (!isAvailable()) {
            throw UnsupportedOperationException("Qwen3-ASR is not supported on this device")
        }
        val directory = modelDir.absoluteFile
        if (!hasRequiredFiles(directory)) {
            throw IOException("Qwen3-ASR model files are missing in $directory")
        }
        val created = nativeCreate(directory.path)
        if (created == 0L) {
            throw IOException("Failed to load Qwen3-ASR model from $directory")
        }
        handle = created
        if (language != null && !nativeSetLanguage(handle, language)) {
            close()
            throw IOException("Qwen3-ASR does not support language: $language")
        }
    }

    /**
     * Transcribe mono 16 kHz float PCM in [-1, 1]. Long inputs are segmented by
     * the native engine; callers should normally pass bounded chunks.
     */
    override fun transcribe(samples: FloatArray): String {
        synchronized(lock) {
            check(handle != 0L) { "QwenAsr is closed" }
            if (samples.isEmpty()) {
                return ""
            }
            val bytes = nativeTranscribe(handle, samples)
                ?: throw IOException("Qwen3-ASR transcription failed")
            return String(bytes, Charsets.UTF_8)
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
        const val MODEL_REPOSITORY = "Qwen/Qwen3-ASR-0.6B"
        const val MODEL_REVISION = "5eb144179a02acc5e5ba31e748d22b0cf3e303b0"
        const val MODELS_PAGE = "https://huggingface.co/$MODEL_REPOSITORY"

        val KNOWN_LANGUAGES = listOf(
            "Chinese", "English", "Cantonese", "Arabic", "German", "French",
            "Spanish", "Portuguese", "Indonesian", "Italian", "Korean", "Russian",
            "Thai", "Vietnamese", "Japanese", "Turkish", "Hindi", "Malay", "Dutch",
            "Swedish", "Danish", "Finnish", "Polish", "Czech", "Filipino",
            "Persian", "Greek", "Romanian", "Hungarian", "Macedonian",
        )

        private val LANGUAGE_CODES = mapOf(
            "Chinese" to "zh",
            "English" to "en",
            "Cantonese" to "yue",
            "Arabic" to "ar",
            "German" to "de",
            "French" to "fr",
            "Spanish" to "es",
            "Portuguese" to "pt",
            "Indonesian" to "id",
            "Italian" to "it",
            "Korean" to "ko",
            "Russian" to "ru",
            "Thai" to "th",
            "Vietnamese" to "vi",
            "Japanese" to "ja",
            "Turkish" to "tr",
            "Hindi" to "hi",
            "Malay" to "ms",
            "Dutch" to "nl",
            "Swedish" to "sv",
            "Danish" to "da",
            "Finnish" to "fi",
            "Polish" to "pl",
            "Czech" to "cs",
            "Filipino" to "fil",
            "Persian" to "fa",
            "Greek" to "el",
            "Romanian" to "ro",
            "Hungarian" to "hu",
            "Macedonian" to "mk",
        )

        private val REQUIRED_FILES = listOf("model.safetensors", "vocab.json", "merges.txt")

        fun supportedLanguages(): List<String> {
            if (!ensureLibraryLoaded()) return KNOWN_LANGUAGES
            val csv = try {
                nativeSupportedLanguages()
            } catch (_: LinkageError) {
                return KNOWN_LANGUAGES
            }
            return csv?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() } ?: KNOWN_LANGUAGES
        }

        fun displayName(languageName: String, locale: java.util.Locale = java.util.Locale.getDefault()): String {
            val code = LANGUAGE_CODES[languageName] ?: return languageName
            val display = java.util.Locale.forLanguageTag(code).getDisplayLanguage(locale)
            return display.takeIf { it.isNotBlank() } ?: languageName
        }

        private const val LIBRARY_NAME = "bcr_qwen_asr"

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
            if (!ensureLibraryLoaded()) {
                return false
            }
            return try {
                nativeAvailable()
            } catch (_: LinkageError) {
                false
            }
        }

        private fun hasRequiredFiles(modelDir: File): Boolean {
            if (!modelDir.isDirectory) {
                return false
            }
            return REQUIRED_FILES.all { name ->
                val file = File(modelDir, name)
                file.isFile && file.length() > 0L
            }
        }

        @JvmStatic
        private external fun nativeAvailable(): Boolean

        @JvmStatic
        private external fun nativeCreate(modelDir: String): Long

        @JvmStatic
        private external fun nativeTranscribe(handle: Long, samples: FloatArray): ByteArray?

        @JvmStatic
        private external fun nativeSetLanguage(handle: Long, language: String): Boolean

        @JvmStatic
        private external fun nativeSupportedLanguages(): String?

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
