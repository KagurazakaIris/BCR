// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.net.toFile
import androidx.documentfile.provider.DocumentFile
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.extension.findFileFast
import com.chiller3.bcr.extension.findOrCreateDirectories
import com.chiller3.bcr.extension.getExtensionFromMimeTypeCompat
import com.chiller3.bcr.extension.toDocumentFile
import com.chiller3.bcr.output.OutputDirUtils
import com.chiller3.bcr.transcription.TranscriptionOutput
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Locale

internal enum class LegacyWebDavRole {
    AUDIO,
    METADATA,
    TRANSCRIPT,
}

internal data class LegacyWebDavSource(
    val file: File,
    val mimeType: String,
    val role: LegacyWebDavRole,
)

internal data class LegacyLocalRestore(
    val audioFile: File,
    val relativePath: String,
)

/**
 * Restores a recording staged by the legacy WebDAV queue into local output storage before the
 * queue entry is deleted.
 */
internal object LegacyWebDavRecording {
    private const val TAG = "LegacyWebDavRecording"
    private const val METADATA_SUFFIX = ".json"
    private const val TRANSCRIPT_SUFFIX = ".transcript.txt"
    private const val METADATA_MIME_TYPE = "application/json"
    private const val TRANSCRIPT_MIME_TYPE = TranscriptionOutput.MIME_TYPE
    private const val MAX_FILENAME_BYTES = 255
    private const val MAX_COLLISION_ATTEMPTS = 1000
    private val UUID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
    )
    private val EXTENSION_REGEX = Regex("^[A-Za-z0-9]{1,12}$")
    private val BCR_AUDIO_EXTENSIONS = mapOf(
        "audio/ogg" to "ogg",
        "audio/mp4" to "m4a",
        "audio/flac" to "flac",
        "audio/x-wav" to "wav",
        "audio/wav" to "wav",
        "audio/amr" to "amr",
        "audio/amr-wb" to "awb",
        "audio/opus" to "opus",
        "audio/mpeg" to "mp3",
    )

    fun restore(
        context: Context,
        entryId: String,
        files: List<Pair<File, String>>,
        finalPath: List<String>,
    ): WebDavLocalRecording {
        val id = normalizeEntryId(entryId)
        val path = validateFinalPath(finalPath)
        val sources = classifySources(files)
        val audio = sources.first { it.role == LegacyWebDavRole.AUDIO }
        val audioExtension = resolveAudioExtension(audio.mimeType, audio.file)

        val app = context.applicationContext ?: context
        val prefs = Preferences(app)
        val candidateUris = ArrayList<Uri>()

        fun addCandidate(uri: Uri?) {
            if (uri == null) return
            if (candidateUris.any { rootKey(it) == rootKey(uri) }) return
            candidateUris.add(uri)
        }

        addCandidate(runCatching { prefs.outputDirOrDefault }.getOrNull())
        addCandidate(runCatching { app.getExternalFilesDir(null)?.let(Uri::fromFile) }
            .getOrNull())
        if (candidateUris.isEmpty()) {
            addCandidate(runCatching { Uri.fromFile(prefs.defaultOutputDir) }.getOrNull())
        }

        var lastError: Exception? = null
        for (uri in candidateUris) {
            try {
                when (uri.scheme) {
                    ContentResolver.SCHEME_FILE -> {
                        val restored = restoreToLocalDirectory(
                            uri.toFile(), id, files, path, audioExtension)
                        return WebDavLocalRecording(
                            Uri.fromFile(restored.audioFile).toString(),
                            restored.relativePath,
                        )
                    }
                    ContentResolver.SCHEME_CONTENT -> {
                        val restored = restoreToContentDirectory(
                            app, uri.toDocumentFile(app), id, files, path, audioExtension)
                        return WebDavLocalRecording(
                            restored.first.uri.toString(),
                            restored.second,
                        )
                    }
                    else -> throw IOException("Unsupported output URI scheme")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore legacy WebDAV recording to ${uri.scheme} output " +
                        "(${e.javaClass.simpleName})")
                lastError = e
            }
        }

        throw IOException("Failed to restore legacy WebDAV recording", lastError)
    }

    private fun rootKey(uri: Uri): String = try {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            Uri.fromFile(uri.toFile().canonicalFile).toString()
        } else {
            uri.toString()
        }
    } catch (_: Exception) {
        uri.toString()
    }

    internal fun normalizeEntryId(entryId: String): String {
        require(UUID_REGEX.matches(entryId)) { "Invalid legacy WebDAV entry ID" }
        return entryId.lowercase(Locale.ROOT)
    }

    internal fun validateFinalPath(finalPath: List<String>): List<String> {
        require(finalPath.isNotEmpty()) { "Legacy output path cannot be empty" }
        return finalPath.map { component ->
            require(component.isNotBlank()) { "Legacy output path component is blank" }
            require(component != "." && component != "..") {
                "Legacy output path cannot contain traversal components"
            }
            require(component.none {
                it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f
            }) {
                "Legacy output path contains an invalid character"
            }
            require(component.toByteArray(StandardCharsets.UTF_8).size <= MAX_FILENAME_BYTES) {
                "Legacy output path component is too long"
            }
            component
        }
    }

    internal fun classifySources(files: List<Pair<File, String>>): List<LegacyWebDavSource> {
        require(files.isNotEmpty()) { "No legacy WebDAV files to restore" }

        var audio: LegacyWebDavSource? = null
        var metadata: LegacyWebDavSource? = null
        var transcript: LegacyWebDavSource? = null

        for ((file, mime) in files) {
            val normalized = normalizeMime(mime)
            val name = file.name.lowercase(Locale.ROOT)
            val role = when {
                normalized.startsWith("audio/") -> LegacyWebDavRole.AUDIO
                normalized == METADATA_MIME_TYPE || normalized.endsWith("+json") ||
                    name.endsWith(METADATA_SUFFIX) -> LegacyWebDavRole.METADATA
                normalized == TRANSCRIPT_MIME_TYPE ||
                    name.endsWith(".transcript.txt") -> LegacyWebDavRole.TRANSCRIPT
                else -> null
            } ?: continue

            require(file.isFile) { "Legacy WebDAV source is missing or not a file" }
            require(!Files.isSymbolicLink(file.toPath())) {
                "Legacy WebDAV source cannot be a symbolic link"
            }

            val source = LegacyWebDavSource(
                file,
                when (role) {
                    LegacyWebDavRole.AUDIO -> normalized
                    LegacyWebDavRole.METADATA -> normalized.ifEmpty { METADATA_MIME_TYPE }
                    LegacyWebDavRole.TRANSCRIPT -> normalized.ifEmpty { TRANSCRIPT_MIME_TYPE }
                },
                role,
            )
            when (role) {
                LegacyWebDavRole.AUDIO -> {
                    require(audio == null) { "Multiple legacy audio files" }
                    audio = source
                }
                LegacyWebDavRole.METADATA -> {
                    require(metadata == null) { "Multiple legacy metadata files" }
                    metadata = source
                }
                LegacyWebDavRole.TRANSCRIPT -> {
                    require(transcript == null) { "Multiple legacy transcript files" }
                    transcript = source
                }
            }
        }

        requireNotNull(audio) { "Legacy recording has no audio file" }
        return listOfNotNull(audio, metadata, transcript)
    }

    internal fun candidateStem(base: String, entryId: String, attempt: Int): String {
        require(attempt >= 0) { "Invalid collision attempt" }
        val id = normalizeEntryId(entryId)
        val suffix = when (attempt) {
            0 -> ""
            1 -> "-$id"
            else -> "-$id-$attempt"
        }
        val suffixBytes = suffix.toByteArray(StandardCharsets.UTF_8).size
        val extensionBytes = TRANSCRIPT_SUFFIX.toByteArray(StandardCharsets.UTF_8).size
        val available = MAX_FILENAME_BYTES - suffixBytes - extensionBytes
        require(available > 0) { "Legacy output filename is too long" }
        val trimmed = truncateUtf8(base, available)
        val stem = trimmed.ifEmpty { truncateUtf8("recording", available) }
        return stem + suffix
    }

    internal fun restoreToLocalDirectory(
        root: File,
        entryId: String,
        files: List<Pair<File, String>>,
        finalPath: List<String>,
        audioExtension: String,
    ): LegacyLocalRestore {
        val id = normalizeEntryId(entryId)
        val path = validateFinalPath(finalPath)
        val sources = classifySources(files)
        val extension = validateExtension(audioExtension)

        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Cannot create local output directory")
        }
        val canonicalRoot = root.canonicalFile
        if (!canonicalRoot.isDirectory) {
            throw IOException("Local output root is not a directory")
        }

        val directories = path.dropLast(1)
        val targetDirectory = if (directories.isEmpty()) {
            canonicalRoot
        } else {
            File(canonicalRoot, directories.joinToString(File.separator))
        }
        val canonicalDirectory = targetDirectory.canonicalFile
        if (!canonicalDirectory.toPath().startsWith(canonicalRoot.toPath())) {
            throw IOException("Legacy output path escapes the output directory")
        }
        if (!canonicalDirectory.exists() && !canonicalDirectory.mkdirs() &&
            !canonicalDirectory.isDirectory
        ) {
            throw IOException("Cannot create local recording directory")
        }
        if (!canonicalDirectory.isDirectory) {
            throw IOException("Local recording target is not a directory")
        }

        val base = path.last()
        for (attempt in 0 until MAX_COLLISION_ATTEMPTS) {
            val stem = candidateStem(base, id, attempt)
            val planned = sources.map { source ->
                source to targetName(stem, source.role, extension)
            }

            val hasConflict = planned.any { (source, name) ->
                val target = File(canonicalDirectory, name)
                if (Files.isSymbolicLink(target.toPath())) {
                    true
                } else if (target.exists()) {
                    !contentEquals(source.file, target)
                } else {
                    false
                }
            }
            if (hasConflict) continue

            try {
                for ((source, name) in planned) {
                    val target = File(canonicalDirectory, name)
                    if (target.exists()) {
                        if (!contentEquals(source.file, target)) throw TargetConflictException()
                        continue
                    }
                    val temp = File(
                        canonicalDirectory,
                        ".legacy-restore-$id-${source.role.name.lowercase(Locale.ROOT)}.tmp",
                    )
                    copyAtomically(source.file, target, temp)
                }
            } catch (_: TargetConflictException) {
                continue
            }

            val audioName = planned.first { it.first.role == LegacyWebDavRole.AUDIO }.second
            return LegacyLocalRestore(
                File(canonicalDirectory, audioName),
                (directories + stem).joinToString("/"),
            )
        }

        throw IOException("Could not find an available legacy recording filename")
    }

    private fun restoreToContentDirectory(
        context: Context,
        root: DocumentFile,
        entryId: String,
        files: List<Pair<File, String>>,
        finalPath: List<String>,
        audioExtension: String,
    ): Pair<DocumentFile, String> {
        val id = normalizeEntryId(entryId)
        val path = validateFinalPath(finalPath)
        val sources = classifySources(files)
        val extension = validateExtension(audioExtension)
        val dirUtils = OutputDirUtils(context, OutputDirUtils.NULL_REDACTOR)

        if (!root.isDirectory) {
            throw IOException("Configured output provider is unavailable")
        }
        val directories = path.dropLast(1)
        val directory = if (directories.isEmpty()) {
            root
        } else {
            root.findOrCreateDirectories(directories)
                ?: throw IOException("Cannot create output directory in provider")
        }
        if (!directory.isDirectory) {
            throw IOException("Output target is not a directory")
        }

        val base = path.last()
        for (attempt in 0 until MAX_COLLISION_ATTEMPTS) {
            val stem = candidateStem(base, id, attempt)
            val planned = sources.map { source ->
                source to targetName(stem, source.role, extension)
            }

            val hasConflict = planned.any { (source, name) ->
                val existing = directory.findFileFast(name)
                existing != null && !contentEquals(context, source.file, existing)
            }
            if (hasConflict) continue

            try {
                for ((source, name) in planned) {
                    val existing = directory.findFileFast(name)
                    if (existing != null) {
                        if (!contentEquals(context, source.file, existing)) {
                            throw TargetConflictException()
                        }
                        continue
                    }
                    writeContentFile(
                        context, dirUtils, directory, name, source, source.file, id, source.role,
                    )
                }
            } catch (_: TargetConflictException) {
                continue
            }

            val audioName = planned.first { it.first.role == LegacyWebDavRole.AUDIO }.second
            val audio = directory.findFileFast(audioName)
                ?: throw IOException("Restored audio file is missing")
            return audio to (directories + stem).joinToString("/")
        }

        throw IOException("Could not find an available legacy recording filename")
    }

    private class TargetConflictException : IOException()

    private fun writeContentFile(
        context: Context,
        dirUtils: OutputDirUtils,
        directory: DocumentFile,
        targetName: String,
        source: LegacyWebDavSource,
        sourceFile: File,
        entryId: String,
        role: LegacyWebDavRole,
    ): DocumentFile {
        val tempName = ".legacy-restore-$entryId-${role.name.lowercase(Locale.ROOT)}.tmp"
        runCatching {
            directory.findFileFast(tempName)?.takeIf { !it.isDirectory }?.delete()
        }

        val temp = directory.createFile(source.mimeType, tempName)
            ?: throw IOException("Cannot create temporary restore file")
        try {
            val pfd = dirUtils.openFile(temp, write = true, truncate = true)
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { output ->
                sourceFile.inputStream().use { it.copyTo(output) }
                output.flush()
                try {
                    Os.fsync(pfd.fileDescriptor)
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EINVAL) throw e
                }
            }

            val existing = directory.findFileFast(targetName)
            if (existing != null) {
                if (contentEquals(context, sourceFile, existing)) {
                    temp.delete()
                    return existing
                }
                throw TargetConflictException()
            }

            if (!temp.renameTo(targetName) || temp.name != targetName) {
                throw IOException("Provider could not assign the requested filename")
            }
            return temp
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
    }

    private fun resolveAudioExtension(mimeType: String, source: File): String {
        val normalized = normalizeMime(mimeType)
        val fromMime = runCatching {
            MimeTypeMap.getSingleton().getExtensionFromMimeTypeCompat(normalized)
        }.getOrNull()
        if (fromMime != null && EXTENSION_REGEX.matches(fromMime)) {
            return fromMime.lowercase(Locale.ROOT)
        }
        BCR_AUDIO_EXTENSIONS[normalized]?.let { return it }
        val fromName = source.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (EXTENSION_REGEX.matches(fromName)) {
            return fromName
        }
        throw IllegalArgumentException("Cannot determine audio extension for legacy recording")
    }

    private fun validateExtension(extension: String): String {
        require(EXTENSION_REGEX.matches(extension)) { "Invalid audio extension" }
        return extension.lowercase(Locale.ROOT)
    }

    private fun normalizeMime(mimeType: String): String =
        mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)

    private fun targetName(stem: String, role: LegacyWebDavRole, extension: String): String =
        when (role) {
            LegacyWebDavRole.AUDIO -> "$stem.$extension"
            LegacyWebDavRole.METADATA -> "$stem$METADATA_SUFFIX"
            LegacyWebDavRole.TRANSCRIPT -> "$stem$TRANSCRIPT_SUFFIX"
        }

    private fun copyAtomically(source: File, target: File, temp: File) {
        if (Files.isSymbolicLink(temp.toPath())) {
            throw IOException("Refusing to use symbolic link as temporary file")
        }
        Files.deleteIfExists(temp.toPath())
        var moved = false
        try {
            FileOutputStream(temp).use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(temp.toPath(), target.toPath())
                moved = true
            } catch (_: FileAlreadyExistsException) {
                if (!contentEquals(source, target)) {
                    throw TargetConflictException()
                }
            }
            if (moved) {
                val lastModified = source.lastModified()
                if (lastModified > 0L) {
                    target.setLastModified(lastModified)
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun contentEquals(source: File, target: File): Boolean {
        if (Files.isSymbolicLink(target.toPath()) || !target.isFile) return false
        if (source.length() != target.length()) return false
        return try {
            source.inputStream().buffered().use { a ->
                target.inputStream().buffered().use { b -> streamsEqual(a, b) }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun contentEquals(context: Context, source: File, target: DocumentFile): Boolean {
        if (target.isDirectory) return false
        return try {
            if (target.uri.scheme == ContentResolver.SCHEME_FILE) {
                contentEquals(source, target.uri.toFile())
            } else {
                val input = context.contentResolver.openInputStream(target.uri) ?: return false
                input.use { targetInput ->
                    source.inputStream().use { sourceInput ->
                        streamsEqual(sourceInput, targetInput)
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun streamsEqual(a: InputStream, b: InputStream): Boolean {
        val bufferA = ByteArray(64 * 1024)
        val bufferB = ByteArray(64 * 1024)
        fun fill(input: InputStream, buffer: ByteArray): Int {
            var offset = 0
            while (offset < buffer.size) {
                val count = input.read(buffer, offset, buffer.size - offset)
                if (count == -1) break
                offset += count
            }
            return offset
        }
        while (true) {
            val countA = fill(a, bufferA)
            val countB = fill(b, bufferB)
            if (countA != countB) return false
            for (i in 0 until countA) {
                if (bufferA[i] != bufferB[i]) return false
            }
            if (countA < bufferA.size) return true
        }
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (value.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return value
        val builder = StringBuilder()
        var used = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val part = String(Character.toChars(codePoint))
            val bytes = part.toByteArray(StandardCharsets.UTF_8).size
            if (used + bytes > maxBytes) break
            builder.append(part)
            used += bytes
            index += Character.charCount(codePoint)
        }
        return builder.toString()
    }
}
