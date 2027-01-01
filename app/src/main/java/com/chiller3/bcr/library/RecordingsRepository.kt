/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.content.ContentResolver
import android.content.Context
import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.net.toFile
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.RecorderThread
import com.chiller3.bcr.extension.getExtensionFromMimeTypeCompat
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.transcription.TranscriptionJobService
import com.chiller3.bcr.transcription.TranscriptionModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * A recording discovered in one of BCR's output locations.
 *
 * [name] is the physical display name of the audio file, including its extension. Companion files
 * are paired with the audio file in the same directory using the physical filename stem, so an
 * audio file named `call.m4a` is paired with `call.json` and `call.transcript.txt` if they exist.
 *
 * [mimeType] is the canonical MIME type of the supported BCR audio container. [lastModified] is in
 * milliseconds since the Unix epoch and [size] is in bytes. Providers that do not report a value
 * yield `0`.
 *
 * [relativePath] is the `/`-separated path of the audio file relative to the selected SAF tree
 * root or local output root, using the actual directory names and physical filename. It is kept in
 * sync when the recording is renamed. [callInfo] contains best-effort details parsed from the
 * companion metadata JSON file, if present and readable.
 */
internal data class LibraryRecording(
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val lastModified: Long,
    val size: Long,
    val metadataUri: Uri?,
    val transcriptUri: Uri?,
    val relativePath: String,
    val callInfo: RecordingCallInfo?,
)

/**
 * Thrown when a rename cannot proceed because transcription is queued or running for the
 * recording. The pending transcription is left untouched so that the caller can retry later.
 */
internal class RecordingTranscriptionPendingException :
    IOException("A transcription is pending for this recording")

/**
 * Data access for the in-app recordings browser.
 *
 * The repository lists both the configured SAF output tree and the app's local output/fallback
 * directories. It only exposes itself through scoped content URIs (using the persisted SAF tree
 * URI) and local file URIs, so no broad storage permissions are required.
 */
internal class RecordingsRepository(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val prefs = Preferences(appContext)
    private val contentResolver = appContext.contentResolver

    /**
     * Maps a tree/document cache key to its parent document ID. Populated while listing and used
     * to avoid traversing the tree again for normal rename/delete operations.
     */
    private val parentCache = ConcurrentHashMap<String, String>()

    private data class MetadataRevision(
        val size: Long,
        val lastModified: Long,
    )

    private data class CachedCallInfo(
        val revision: MetadataRevision,
        val callInfo: RecordingCallInfo?,
    )

    /**
     * Caches parsed metadata keyed by metadata URI and file revision so repeated refreshes avoid
     * re-reading unchanged metadata files. Bounded to avoid unbounded growth on large libraries.
     */
    private val callInfoCache = ConcurrentHashMap<String, CachedCallInfo>()

    /**
     * List all supported recordings, recursively, from the configured SAF tree and the local
     * output/fallback directories. Unavailable or revoked providers are skipped so that locally
     * available recordings are still returned.
     *
     * Results are sorted newest-first by call timestamp from [LibraryRecording.callInfo] when
     * available, falling back to [LibraryRecording.lastModified], with [LibraryRecording.lastModified],
     * [LibraryRecording.name], and URI as tie breakers.
     */
    suspend fun list(): List<LibraryRecording> = withContext(Dispatchers.IO) {
        val recordings = LinkedHashMap<String, LibraryRecording>()

        try {
            val outputDir = prefs.outputDir
            if (outputDir != null) {
                when (outputDir.scheme) {
                    ContentResolver.SCHEME_CONTENT -> collectContentRoot(outputDir, recordings)
                    ContentResolver.SCHEME_FILE -> {
                        val file = try {
                            outputDir.toFile()
                        } catch (_: Exception) {
                            null
                        }
                        if (file != null && isKnownLocalOutputDir(file)) {
                            collectLocalRoot(file, recordings)
                        } else if (file != null) {
                            Log.w(TAG, "Ignoring local output directory outside BCR storage")
                        }
                    }
                    else -> Log.w(TAG, "Ignoring unsupported output URI scheme")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list configured output directory (${e.javaClass.simpleName})")
        }

        // Always include the local default/fallback directory. This is where BCR writes
        // recordings before moving them and where recordings remain if a move fails.
        val seenLocalRoots = HashSet<String>()
        for (root in localOutputRoots()) {
            val key = try {
                root.canonicalPath
            } catch (_: Exception) {
                root.absolutePath
            }
            if (seenLocalRoots.add(key)) {
                collectLocalRoot(root, recordings)
            }
        }

        recordings.values.sortedWith(
            compareByDescending<LibraryRecording> { recording ->
                recording.callInfo?.timestamp?.takeIf { it > 0L } ?: recording.lastModified
            }
                .thenByDescending { it.lastModified }
                .thenBy { it.name.lowercase(Locale.ROOT) }
                .thenBy { it.uri.toString() }
        )
    }

    /**
     * Read a UTF-8 text file (metadata JSON or transcript) through its file or content URI.
     *
     * @throws IOException if the file cannot be opened or read.
     */
    suspend fun readText(uri: Uri): String = withContext(Dispatchers.IO) {
        when (uri.scheme) {
            ContentResolver.SCHEME_FILE, ContentResolver.SCHEME_CONTENT -> Unit
            else -> throw IllegalArgumentException("Unsupported URI scheme")
        }
        val input = contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("Could not open file")
        input.use { stream ->
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(4096)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (result.length + count > MAX_TEXT_CHARS) {
                        throw IOException("Recording text is too large to display")
                    }
                    result.append(buffer, 0, count)
                }
                result.toString()
            }
        }
    }

    /**
     * Stream a UTF-8 text file through [matcher] without applying the UI text display size limit.
     * Reading stops early once the matcher has found every keyword.
     *
     * @throws IOException if the file cannot be opened or read.
     */
    suspend fun matchesText(uri: Uri, matcher: TranscriptSearchMatcher): Boolean =
        withContext(Dispatchers.IO) {
            when (uri.scheme) {
                ContentResolver.SCHEME_FILE, ContentResolver.SCHEME_CONTENT -> Unit
                else -> throw IllegalArgumentException("Unsupported URI scheme")
            }
            val input = contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException("Could not open file")
            input.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(STREAM_SEARCH_BUFFER_CHARS)
                while (true) {
                    ensureActive()
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (matcher.feed(buffer, 0, count)) {
                        return@withContext true
                    }
                }
            }
            matcher.finish()
        }

    /**
     * Rename a recording and, when [includeCompanions] is true, its paired metadata/transcript
     * files.
     *
     * [name] is the new filename **stem without the audio extension**. Leading/trailing whitespace
     * is trimmed. For convenience, if [name] ends with the recording's current audio extension
     * (case-insensitively), that trailing extension is removed. The original audio extension is
     * always preserved. Names containing path separators, control characters, characters rejected
     * by Android's MediaProvider, or names that are too long are rejected.
     *
     * Only companions shown to and confirmed by the user are renamed. Companion mutation is
     * skipped whenever multiple audio files share the same physical filename stem, and renaming
     * to a stem already used by another audio file is rejected.
     *
     * Collisions with any existing audio, metadata, or transcript filename in the same directory
     * (case-insensitively) are rejected instead of overwriting the other file. If a transcription
     * is pending for the recording, [RecordingTranscriptionPendingException] is thrown before
     * anything is changed.
     *
     * On partial failure, already-renamed files are moved back to their original names on a
     * best-effort basis. The returned object contains the new audio URI/name and the renamed
     * metadata and transcript URIs, if those files were included. When [includeCompanions] is
     * false, the returned metadata/transcript URIs are null because old companions remain at the
     * old name.
     *
     * @throws IllegalArgumentException if [name] is invalid.
     * @throws FileAlreadyExistsException if a target filename or target audio stem already exists.
     * @throws RecordingTranscriptionPendingException if transcription is pending for the recording.
     * @throws IOException if the recording no longer exists or a rename fails.
     */
    suspend fun rename(
        recording: LibraryRecording,
        name: String,
        includeCompanions: Boolean,
    ): LibraryRecording = withContext(Dispatchers.IO) {
        if (RecorderThread.isActiveOutput(recording.uri)) throw IOException("Recording is active")
        val oldName = recording.name
        val oldDot = oldName.lastIndexOf('.')
        if (oldDot <= 0 || oldDot == oldName.length - 1) {
            throw IllegalArgumentException("Recording has an invalid filename")
        }
        val oldStem = oldName.substring(0, oldDot)
        val extension = oldName.substring(oldDot)
        val newStem = normalizeRenameStem(extension, name)
        val targetAudioName = newStem + extension
        if (targetAudioName == oldName) {
            return@withContext recording
        }

        when (recording.uri.scheme) {
            ContentResolver.SCHEME_FILE -> renameLocal(
                recording,
                oldName,
                oldStem,
                newStem,
                targetAudioName,
                includeCompanions,
            )
            ContentResolver.SCHEME_CONTENT -> renameContent(
                recording,
                oldName,
                oldStem,
                newStem,
                targetAudioName,
                includeCompanions,
            )
            else -> throw IllegalArgumentException("Unsupported URI scheme")
        }
    }

    /**
     * Delete the audio file and, when [includeCompanions] is true, its paired metadata and
     * transcript files.
     *
     * Only companions shown to and confirmed by the user are deleted. Companion deletion is
     * skipped whenever multiple audio files share the same physical filename stem.
     *
     * A pending local transcription is cancelled first. The audio file is deleted before its
     * companion files so that if deleting the audio fails, metadata and transcripts are left
     * untouched. Companion files are all attempted even if one fails; any failures are reported
     * after all deletion attempts. Missing files are treated as already deleted.
     *
     * @throws IllegalArgumentException if a target is a directory.
     * @throws IOException if deleting the audio fails or one or more companion files could not be
     *   deleted.
     */
    suspend fun delete(recording: LibraryRecording, includeCompanions: Boolean) =
        withContext(Dispatchers.IO) {
            if (RecorderThread.isActiveOutput(recording.uri)) throw IOException("Recording is active")
            val audio = inspectDeleteTarget(recording.uri)
            if (audio == DeleteTarget.Missing) return@withContext

            // Inspect everything before deleting anything so a directory/symlink or inaccessible
            // target aborts the operation without touching the audio file.
            val companions = companionUris(recording, includeCompanions).map(::inspectDeleteTarget)

            TranscriptionJobService.cancelPending(appContext, recording.uri)
            // Delete audio first. A failure here leaves the companion files untouched.
            deleteTarget(audio)

            val failures = ArrayList<Exception>()
            for (target in companions) {
                try {
                    deleteTarget(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures.add(e)
                }
            }
            if (failures.isNotEmpty()) {
                val error = IOException(
                    "Recording was deleted, but some companion files could not be deleted")
                failures.forEach(error::addSuppressed)
                throw error
            }
        }

    private fun companionUris(
        recording: LibraryRecording,
        includeCompanions: Boolean,
    ): List<Uri> {
        if (!includeCompanions) return emptyList()
        val stem = recording.name.substringBeforeLast('.', "")
        if (stem.isEmpty()) return emptyList()
        val names = listOf("$stem$METADATA_SUFFIX", "$stem$TRANSCRIPT_SUFFIX")
        return if (recording.uri.scheme == ContentResolver.SCHEME_FILE) {
            val parent = recording.uri.toFile().parentFile ?: throw IOException("Missing parent")
            val children = parent.listFiles()?.associateBy { it.name }
                ?: throw IOException("Could not list recording directory")
            if (audioStemCounts(children.keys)[stem] != 1) return emptyList()
            selectedLocalCompanionFiles(recording, children).map(Uri::fromFile)
        } else {
            val tree = treeUriOfDocument(recording.uri)
            val docId = DocumentsContract.getDocumentId(recording.uri)
            val children = findContentParent(tree, docId).children
                .filterNot { it.isDirectory }.associateBy { it.name }
            if (audioStemCounts(children.keys)[stem] != 1) return emptyList()
            val selectedIds = selectedContentCompanionIds(recording)
            names.mapNotNull { name ->
                children[name]?.takeIf { it.docId in selectedIds }?.uri
            }.distinct()
        }
    }

    private fun selectedContentCompanionIds(recording: LibraryRecording): Set<String> {
        val ids = HashSet<String>()
        for (uri in listOfNotNull(recording.metadataUri, recording.transcriptUri)) {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) continue
            try {
                ids.add(DocumentsContract.getDocumentId(uri))
            } catch (_: Exception) {
            }
        }
        return ids
    }

    private fun selectedLocalCompanionFiles(
        recording: LibraryRecording,
        childrenByName: Map<String, File>,
    ): List<File> {
        val stem = recording.name.substringBeforeLast('.', "")
        if (stem.isEmpty()) return emptyList()
        val result = ArrayList<File>()
        val candidates = listOf(
            recording.metadataUri to "$stem$METADATA_SUFFIX",
            recording.transcriptUri to "$stem$TRANSCRIPT_SUFFIX",
        )
        for ((uri, name) in candidates) {
            if (uri == null || uri.scheme != ContentResolver.SCHEME_FILE) continue
            val child = childrenByName[name] ?: continue
            if (child.isDirectory || isSymbolicLink(child) || !child.isFile) continue
            val selected = try {
                uri.toFile()
            } catch (_: Exception) {
                null
            } ?: continue
            val same = try {
                selected.canonicalFile == child.canonicalFile
            } catch (_: Exception) {
                selected.absolutePath == child.absolutePath
            }
            if (same) result.add(child)
        }
        return result
    }

    private data class ContentEntry(
        val docId: String,
        val uri: Uri,
        val name: String,
        val size: Long,
        val lastModified: Long,
        val isDirectory: Boolean,
    )

    private data class ContentDirectory(
        val docId: String,
        val children: List<ContentEntry>,
    )

    private data class LocalDirectoryTask(
        val dir: File,
        val depth: Int,
        val relativeSegments: List<String>,
    )

    private data class ContentDirectoryTask(
        val docId: String,
        val depth: Int,
        val relativeSegments: List<String>,
    )

    private fun localOutputRoots() = listOfNotNull(
        appContext.getExternalFilesDir(null),
        prefs.directBootCompletedDir,
    )

    private fun isKnownLocalOutputDir(file: File): Boolean {
        val target = try {
            file.canonicalFile
        } catch (_: Exception) {
            return false
        }
        return localOutputRoots().any { known ->
            try {
                known.canonicalFile == target
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun isSymbolicLink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Exception) {
        false
    }

    private fun collectLocalRoot(root: File, recordings: MutableMap<String, LibraryRecording>) {
        val canonicalRoot = try {
            root.canonicalFile
        } catch (_: Exception) {
            Log.w(TAG, "Failed to resolve local output directory")
            return
        }
        if (!canonicalRoot.isDirectory) return

        val queue = ArrayDeque<LocalDirectoryTask>()
        queue.add(LocalDirectoryTask(root.absoluteFile, 0, emptyList()))
        val visitedDirs = HashSet<String>()
        var directoryCount = 0

        while (queue.isNotEmpty()) {
            val (dir, depth, relativeSegments) = queue.removeFirst()
            val canonical = try {
                dir.canonicalPath
            } catch (_: Exception) {
                continue
            }
            if (!visitedDirs.add(canonical)) continue
            if (++directoryCount > MAX_DIRECTORIES_PER_ROOT) {
                Log.w(TAG, "Stopping local directory traversal at directory limit")
                break
            }
            if (depth > MAX_TRAVERSAL_DEPTH) continue

            val children = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: continue

            val filesByName = HashMap<String, File>()
            val subdirs = ArrayList<Pair<File, String>>()
            for (child in children) {
                val childName = child.name
                if (childName.isEmpty() || isSymbolicLink(child)) continue
                if (child.isDirectory) {
                    if (depth == 0 && childName in TranscriptionModel.EXTERNAL_DIRECTORY_NAMES) continue
                    if (!isSafeRelativePathSegment(childName)) {
                        Log.w(TAG, "Skipping local directory with unsafe name")
                        continue
                    }
                    subdirs.add(child to childName)
                } else if (child.isFile) {
                    if (!isSafeRelativePathSegment(childName)) {
                        Log.w(TAG, "Skipping local file with unsafe name")
                        continue
                    }
                    filesByName[childName] = child
                }
            }

            collectLocalRecordings(filesByName, recordings, relativeSegments)

            if (depth < MAX_TRAVERSAL_DEPTH) {
                for ((subdir, segment) in subdirs) {
                    queue.add(LocalDirectoryTask(subdir, depth + 1, relativeSegments + segment))
                }
            }
        }
    }

    private fun collectLocalRecordings(
        filesByName: Map<String, File>,
        recordings: MutableMap<String, LibraryRecording>,
        relativeDir: List<String>,
    ) {
        val counts = audioStemCounts(filesByName.keys)
        for ((name, file) in filesByName) {
            val mimeType = audioMimeTypeForName(name) ?: continue
            val relativePath = safeRelativePath(relativeDir, name) ?: continue
            val uri = Uri.fromFile(file)
            if (RecorderThread.isActiveOutput(uri)) continue
            val stem = name.substring(0, name.lastIndexOf('.'))
            val metadata = filesByName["$stem$METADATA_SUFFIX"].takeIf { counts[stem] == 1 }
            val transcript = filesByName["$stem$TRANSCRIPT_SUFFIX"].takeIf { counts[stem] == 1 }
            val metadataUri = metadata?.let(Uri::fromFile)
            val callInfo = metadata?.let { metadataFile ->
                resolveCallInfo(
                    Uri.fromFile(metadataFile),
                    metadataFile.length().coerceAtLeast(0L),
                    metadataFile.lastModified().coerceAtLeast(0L),
                )
            }
            val recording = LibraryRecording(
                uri = uri,
                name = name,
                mimeType = mimeType,
                lastModified = file.lastModified().coerceAtLeast(0L),
                size = file.length().coerceAtLeast(0L),
                metadataUri = metadataUri,
                transcriptUri = transcript?.let(Uri::fromFile),
                relativePath = relativePath,
                callInfo = callInfo,
            )
            recordings.putIfAbsent(recording.uri.toString(), recording)
        }
    }

    private fun collectContentRoot(
        treeUri: Uri,
        recordings: MutableMap<String, LibraryRecording>,
    ) {
        try {
            if (!DocumentsContract.isTreeUri(treeUri)) {
                Log.w(TAG, "Configured content URI is not a tree URI")
                return
            }
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            if (rootDocId.isEmpty()) return

            val queue = ArrayDeque<ContentDirectoryTask>()
            queue.add(ContentDirectoryTask(rootDocId, 0, emptyList()))
            val visitedDirs = HashSet<String>()
            visitedDirs.add(rootDocId)
            var directoryCount = 0

            while (queue.isNotEmpty()) {
                val (parentDocId, depth, relativeSegments) = queue.removeFirst()
                if (depth > MAX_TRAVERSAL_DEPTH) continue
                if (++directoryCount > MAX_DIRECTORIES_PER_ROOT) {
                    Log.w(TAG, "Stopping SAF directory traversal at directory limit")
                    break
                }

                val children = queryContentChildren(treeUri, parentDocId) ?: continue
                val filesByName = HashMap<String, ContentEntry>()
                val subdirs = ArrayList<ContentDirectoryTask>()

                for (entry in children) {
                    parentCache[contentCacheKey(treeUri, entry.docId)] = parentDocId
                    if (entry.isDirectory) {
                        if (depth == 0 && entry.name in TranscriptionModel.EXTERNAL_DIRECTORY_NAMES) continue
                        if (!isSafeRelativePathSegment(entry.name)) {
                            Log.w(TAG, "Skipping SAF directory with unsafe name")
                            continue
                        }
                        if (visitedDirs.add(entry.docId)) {
                            subdirs.add(
                                ContentDirectoryTask(
                                    entry.docId,
                                    depth + 1,
                                    relativeSegments + entry.name,
                                )
                            )
                        }
                    } else {
                        if (!isSafeRelativePathSegment(entry.name)) {
                            Log.w(TAG, "Skipping SAF file with unsafe name")
                            continue
                        }
                        filesByName[entry.name] = entry
                    }
                }

                collectContentRecordings(filesByName, recordings, relativeSegments)

                if (depth < MAX_TRAVERSAL_DEPTH) {
                    for (task in subdirs) {
                        queue.add(task)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list SAF output directory (${e.javaClass.simpleName})")
        }
    }

    private fun collectContentRecordings(
        filesByName: Map<String, ContentEntry>,
        recordings: MutableMap<String, LibraryRecording>,
        relativeDir: List<String>,
    ) {
        val counts = audioStemCounts(filesByName.keys)
        for ((name, entry) in filesByName) {
            val mimeType = audioMimeTypeForName(name) ?: continue
            val relativePath = safeRelativePath(relativeDir, name) ?: continue
            if (RecorderThread.isActiveOutput(entry.uri)) continue
            val stem = name.substring(0, name.lastIndexOf('.'))
            val metadata = filesByName["$stem$METADATA_SUFFIX"].takeIf { counts[stem] == 1 }
            val transcript = filesByName["$stem$TRANSCRIPT_SUFFIX"].takeIf { counts[stem] == 1 }
            val callInfo = metadata?.let {
                resolveCallInfo(it.uri, it.size, it.lastModified)
            }
            val recording = LibraryRecording(
                uri = entry.uri,
                name = name,
                mimeType = mimeType,
                lastModified = entry.lastModified,
                size = entry.size,
                metadataUri = metadata?.uri,
                transcriptUri = transcript?.uri,
                relativePath = relativePath,
                callInfo = callInfo,
            )
            recordings.putIfAbsent(recording.uri.toString(), recording)
        }
    }

    private fun audioStemCounts(names: Collection<String>) = names.asSequence()
        .filter { audioMimeTypeForName(it) != null }
        .groupingBy { it.substringBeforeLast('.') }
        .eachCount()

    private fun isSafeRelativePathSegment(segment: String): Boolean {
        if (segment.isEmpty() || segment == "." || segment == "..") return false
        for (ch in segment) {
            if (ch == '/' || ch == '\\' || ch == '\u0000' || ch < ' ' || ch == '\u007f') {
                return false
            }
        }
        return true
    }

    private fun safeRelativePath(relativeDir: List<String>, name: String): String? {
        if (!isSafeRelativePathSegment(name)) return null
        if (relativeDir.any { !isSafeRelativePathSegment(it) }) return null
        return (relativeDir + name).joinToString("/")
    }

    private fun replaceRelativePathBasename(relativePath: String, newName: String): String {
        val parent = relativePath.substringBeforeLast('/', "")
        return if (parent.isEmpty()) newName else "$parent/$newName"
    }

    private fun resolveCallInfo(
        metadataUri: Uri,
        size: Long,
        lastModified: Long,
    ): RecordingCallInfo? {
        val key = metadataUri.toString()
        val revision = MetadataRevision(size, lastModified)
        val hasRevision = size > 0L || lastModified > 0L
        val cached = if (hasRevision) callInfoCache[key] else null
        if (cached != null && cached.revision == revision) {
            return cached.callInfo
        }

        val callInfo = readBoundedMetadata(metadataUri)?.let(::parseRecordingCallInfo)
        if (hasRevision) {
            if (callInfoCache.size >= MAX_CALL_INFO_CACHE_ENTRIES &&
                !callInfoCache.containsKey(key)
            ) {
                callInfoCache.clear()
            }
            callInfoCache[key] = CachedCallInfo(revision, callInfo)
        }
        return callInfo
    }

    private fun readBoundedMetadata(uri: Uri): String? {
        return try {
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (total + count > MAX_METADATA_BYTES) return null
                    out.write(buffer, 0, count)
                    total += count
                }
                out.toByteArray().toString(Charsets.UTF_8)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun queryContentChildren(treeUri: Uri, parentDocId: String): List<ContentEntry>? {
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to build child URI (${e.javaClass.simpleName})")
            return null
        }
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val cursor = try {
            contentResolver.query(childrenUri, projection, null, null, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query SAF directory (${e.javaClass.simpleName})")
            return null
        } ?: run {
            Log.w(TAG, "SAF directory query returned null cursor")
            return null
        }

        cursor.use { c ->
            val idIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idIndex < 0 || nameIndex < 0) {
                Log.w(TAG, "SAF directory query omitted required columns")
                return null
            }
            val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            val result = ArrayList<ContentEntry>()
            while (c.moveToNext()) {
                if (c.isNull(idIndex) || c.isNull(nameIndex)) continue
                val docId = c.getString(idIndex) ?: continue
                val name = c.getString(nameIndex) ?: continue
                if (docId.isEmpty() || name.isEmpty()) continue

                val mimeType = if (mimeIndex >= 0 && !c.isNull(mimeIndex)) {
                    c.getString(mimeIndex)
                } else {
                    null
                }
                val isDirectory = mimeType.equals(
                    DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)
                val size = if (sizeIndex >= 0 && !c.isNull(sizeIndex)) {
                    c.getLong(sizeIndex).coerceAtLeast(0L)
                } else {
                    0L
                }
                val lastModified = if (modifiedIndex >= 0 && !c.isNull(modifiedIndex)) {
                    c.getLong(modifiedIndex).coerceAtLeast(0L)
                } else {
                    0L
                }
                val uri = try {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                } catch (_: Exception) {
                    continue
                }
                result.add(ContentEntry(docId, uri, name, size, lastModified, isDirectory))
            }
            return result
        }
    }

    private fun normalizeRenameStem(extension: String, rawName: String): String {
        var stem = rawName.trim()
        if (stem.endsWith(extension, ignoreCase = true)) {
            stem = stem.substring(0, stem.length - extension.length).trimEnd()
        }
        if (stem.isEmpty()) throw IllegalArgumentException("Name must not be empty")
        if (stem == "." || stem == "..") throw IllegalArgumentException("Invalid name")

        var index = 0
        while (index < stem.length) {
            val codePoint = stem.codePointAt(index)
            if (codePoint == '/'.code || codePoint == '\\'.code ||
                isInvalidFileNameCodePoint(codePoint)
            ) {
                throw IllegalArgumentException("Name contains invalid characters")
            }
            index += Character.charCount(codePoint)
        }

        val stemBytes = stem.toByteArray(Charsets.UTF_8).size
        val suffixBytes = listOf(extension, METADATA_SUFFIX, TRANSCRIPT_SUFFIX)
            .maxOf { it.toByteArray(Charsets.UTF_8).size }
        if (stemBytes + suffixBytes > MAX_NAME_BYTES) {
            throw IllegalArgumentException("Name is too long")
        }
        return stem
    }

    private fun isInvalidFileNameCodePoint(codePoint: Int): Boolean = when (codePoint) {
        '"'.code, '*'.code, '/'.code, ':'.code, '<'.code, '>'.code, '?'.code, '\\'.code,
        '|'.code, in 0x00..0x1f, 0x7f -> true
        else -> UCharacter.hasBinaryProperty(codePoint, UProperty.DEFAULT_IGNORABLE_CODE_POINT)
    }

    private fun renameLocal(
        recording: LibraryRecording,
        oldName: String,
        oldStem: String,
        newStem: String,
        targetAudioName: String,
        includeCompanions: Boolean,
    ): LibraryRecording {
        val source = recording.uri.toFile()
        if (source.name != oldName) throw IOException("Recording has changed")
        if (isSymbolicLink(source)) throw IOException("Refusing to rename a symbolic link")
        if (!source.exists()) throw FileNotFoundException("Recording no longer exists")
        if (!source.isFile) throw IOException("Recording is not a regular file")
        val parent = source.parentFile ?: throw IOException("Recording has no parent directory")
        val children = try {
            parent.listFiles()
        } catch (_: Exception) {
            null
        } ?: throw IOException("Could not access recording directory")

        val childrenByName = HashMap<String, File>()
        for (child in children) {
            childrenByName[child.name] = child
        }

        val metaName = oldStem + METADATA_SUFFIX
        val transcriptName = oldStem + TRANSCRIPT_SUFFIX
        val uniqueStem = audioStemCounts(childrenByName.keys)[oldStem] == 1
        val selectedCompanions = if (includeCompanions && uniqueStem) {
            selectedLocalCompanionFiles(recording, childrenByName)
        } else {
            emptyList()
        }
        val metaSource = selectedCompanions.firstOrNull { it.name == metaName }
        val transcriptSource = selectedCompanions.firstOrNull { it.name == transcriptName }
        val targetMetaName = newStem + METADATA_SUFFIX
        val targetTranscriptName = newStem + TRANSCRIPT_SUFFIX

        // Do not create a second audio file with an already-used physical stem. The read path
        // intentionally refuses to associate companions when a stem is ambiguous, so allowing
        // this would silently hide an existing recording's paired files.
        if (children.any { candidate ->
                candidate.name != oldName &&
                    audioMimeTypeForName(candidate.name) != null &&
                    candidate.name.substringBeforeLast('.') == newStem
            }
        ) {
            throw FileAlreadyExistsException(targetAudioName)
        }

        val sourceNames = buildSet {
            add(oldName)
            if (metaSource != null) add(metaName)
            if (transcriptSource != null) add(transcriptName)
        }
        for (targetName in listOf(targetAudioName, targetMetaName, targetTranscriptName)) {
            val conflict = children.firstOrNull { candidate ->
                candidate.name.equals(targetName, ignoreCase = true) &&
                    candidate.name !in sourceNames
            }
            if (conflict != null) throw FileAlreadyExistsException(targetName)
        }

        if (TranscriptionJobService.hasPending(appContext, recording.uri)) {
            throw RecordingTranscriptionPendingException()
        }

        val operations = ArrayList<Pair<File, String>>()
        operations.add(source to targetAudioName)
        if (metaSource != null) operations.add(metaSource to targetMetaName)
        if (transcriptSource != null) operations.add(transcriptSource to targetTranscriptName)

        val completed = ArrayList<Pair<File, File>>()
        try {
            for ((from, toName) in operations) {
                val to = File(parent, toName)
                try {
                    Files.move(from.toPath(), to.toPath())
                } catch (e: FileAlreadyExistsException) {
                    throw e
                } catch (e: IOException) {
                    throw IOException("Failed to rename file", e)
                }
                completed.add(to to from)
            }
        } catch (e: Exception) {
            rollbackLocal(completed, e)
            throw e
        }

        val newAudio = File(parent, targetAudioName)
        val newMetadata = metaSource?.let { File(parent, targetMetaName) }
        val newTranscript = transcriptSource?.let { File(parent, targetTranscriptName) }
        return recording.copy(
            uri = Uri.fromFile(newAudio),
            name = targetAudioName,
            metadataUri = newMetadata?.let(Uri::fromFile),
            transcriptUri = newTranscript?.let(Uri::fromFile),
            relativePath = replaceRelativePathBasename(recording.relativePath, targetAudioName),
        )
    }

    private fun rollbackLocal(completed: List<Pair<File, File>>, failure: Exception) {
        for ((current, original) in completed.asReversed()) {
            try {
                Files.move(current.toPath(), original.toPath())
            } catch (e: Exception) {
                failure.addSuppressed(e)
            }
        }
    }

    private fun renameContent(
        recording: LibraryRecording,
        oldName: String,
        oldStem: String,
        newStem: String,
        targetAudioName: String,
        includeCompanions: Boolean,
    ): LibraryRecording {
        val treeUri = treeUriOfDocument(recording.uri)
        val audioDocId = try {
            DocumentsContract.getDocumentId(recording.uri)
        } catch (e: Exception) {
            throw IOException("Malformed recording URI", e)
        }
        val parent = findContentParent(treeUri, audioDocId)
        val audioEntry = parent.children.firstOrNull { it.docId == audioDocId }
            ?: throw FileNotFoundException("Recording no longer exists")
        if (audioEntry.isDirectory) throw IOException("Recording is a directory")
        if (audioEntry.name != oldName) throw IOException("Recording has changed")

        val filesByName = HashMap<String, ContentEntry>()
        for (entry in parent.children) {
            if (!entry.isDirectory) {
                filesByName.putIfAbsent(entry.name, entry)
            }
        }
        val metaName = oldStem + METADATA_SUFFIX
        val transcriptName = oldStem + TRANSCRIPT_SUFFIX
        val uniqueStem = audioStemCounts(filesByName.keys)[oldStem] == 1
        val selectedDocIds = selectedContentCompanionIds(recording)
        val metaEntry = filesByName[metaName]?.takeIf {
            includeCompanions && uniqueStem && it.docId in selectedDocIds
        }
        val transcriptEntry = filesByName[transcriptName]?.takeIf {
            includeCompanions && uniqueStem && it.docId in selectedDocIds
        }
        val targetMetaName = newStem + METADATA_SUFFIX
        val targetTranscriptName = newStem + TRANSCRIPT_SUFFIX

        // See renameLocal(): do not create an ambiguous duplicate audio stem.
        if (parent.children.any { candidate ->
                !candidate.isDirectory &&
                    candidate.docId != audioEntry.docId &&
                    audioMimeTypeForName(candidate.name) != null &&
                    candidate.name.substringBeforeLast('.') == newStem
            }
        ) {
            throw FileAlreadyExistsException(targetAudioName)
        }

        val sourceDocIds = buildSet {
            add(audioEntry.docId)
            if (metaEntry != null) add(metaEntry.docId)
            if (transcriptEntry != null) add(transcriptEntry.docId)
        }
        for (targetName in listOf(targetAudioName, targetMetaName, targetTranscriptName)) {
            val conflict = parent.children.firstOrNull { candidate ->
                candidate.name.equals(targetName, ignoreCase = true) &&
                    candidate.docId !in sourceDocIds
            }
            if (conflict != null) throw FileAlreadyExistsException(targetName)
        }

        if (TranscriptionJobService.hasPending(appContext, recording.uri)) {
            throw RecordingTranscriptionPendingException()
        }

        val completed = ArrayList<Pair<ContentEntry, String>>()
        val renamedAudio: ContentEntry
        val renamedMetadata: ContentEntry?
        val renamedTranscript: ContentEntry?
        try {
            renamedAudio = renameContentEntry(treeUri, audioEntry, targetAudioName)
            completed.add(renamedAudio to audioEntry.name)

            renamedMetadata = metaEntry?.let { entry ->
                renameContentEntry(treeUri, entry, targetMetaName).also {
                    completed.add(it to entry.name)
                }
            }
            renamedTranscript = transcriptEntry?.let { entry ->
                renameContentEntry(treeUri, entry, targetTranscriptName).also {
                    completed.add(it to entry.name)
                }
            }
        } catch (e: Exception) {
            for ((current, originalName) in completed.asReversed()) {
                try {
                    renameContentEntry(treeUri, current, originalName)
                } catch (rollbackError: Exception) {
                    e.addSuppressed(rollbackError)
                }
            }
            throw e
        }

        for (entry in listOfNotNull(renamedAudio, renamedMetadata, renamedTranscript)) {
            parentCache[contentCacheKey(treeUri, entry.docId)] = parent.docId
        }

        return recording.copy(
            uri = renamedAudio.uri,
            name = renamedAudio.name,
            metadataUri = renamedMetadata?.uri,
            transcriptUri = renamedTranscript?.uri,
            relativePath = replaceRelativePathBasename(recording.relativePath, renamedAudio.name),
        )
    }

    private fun renameContentEntry(
        treeUri: Uri,
        entry: ContentEntry,
        targetName: String,
    ): ContentEntry {
        val resultUri = try {
            DocumentsContract.renameDocument(contentResolver, entry.uri, targetName)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to rename file", e)
        }

        val (newUri, newDocId) = resolveRenamedDocumentUri(
            treeUri, entry.uri, entry.docId, resultUri)
        val actualName = queryDocumentDisplayName(newUri)
        if (actualName == null) {
            if (resultUri == null) throw IOException("Could not verify renamed file")
            return entry.copy(uri = newUri, docId = newDocId, name = targetName)
        }
        if (actualName == targetName) {
            return entry.copy(uri = newUri, docId = newDocId, name = actualName)
        }

        // The provider chose a different display name (often due to an unexpected collision).
        // Try to restore the old name before reporting failure.
        val error = IOException("Provider chose a different name for the renamed file")
        try {
            val restoredResult = DocumentsContract.renameDocument(
                contentResolver, newUri, entry.name)
            val (restoredUri, _) = resolveRenamedDocumentUri(
                treeUri, newUri, newDocId, restoredResult)
            val restoredName = queryDocumentDisplayName(restoredUri)
            if (restoredName != null && restoredName != entry.name) {
                error.addSuppressed(IOException("Could not restore original filename"))
            }
        } catch (e: Exception) {
            error.addSuppressed(e)
        }
        throw error
    }

    private fun resolveRenamedDocumentUri(
        treeUri: Uri,
        originalUri: Uri,
        originalDocId: String,
        resultUri: Uri?,
    ): Pair<Uri, String> {
        if (resultUri == null) return originalUri to originalDocId
        val docId = try {
            DocumentsContract.getDocumentId(resultUri)
        } catch (_: Exception) {
            originalDocId
        }
        val uri = try {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        } catch (_: Exception) {
            resultUri
        }
        return uri to docId
    }

    private fun queryDocumentDisplayName(uri: Uri): String? {
        val cursor = try {
            contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query document name (${e.javaClass.simpleName})")
            return null
        } ?: return null
        cursor.use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }

    private fun treeUriOfDocument(uri: Uri): Uri {
        val authority = uri.authority ?: throw IOException("Malformed document URI")
        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            throw IOException("Unsupported document URI", e)
        }
        return try {
            DocumentsContract.buildTreeDocumentUri(authority, treeId)
        } catch (e: Exception) {
            throw IOException("Malformed document tree URI", e)
        }
    }

    private fun contentCacheKey(treeUri: Uri, docId: String): String {
        val treeId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            treeUri.toString()
        }
        return "${treeUri.authority}|$treeId|$docId"
    }

    private fun findContentParent(treeUri: Uri, targetDocId: String): ContentDirectory {
        val targetKey = contentCacheKey(treeUri, targetDocId)
        val cachedParent = parentCache[targetKey]
        if (cachedParent != null) {
            val children = queryContentChildren(treeUri, cachedParent)
            if (children != null && children.any { it.docId == targetDocId }) {
                return ContentDirectory(cachedParent, children)
            }
        }

        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            throw IOException("Invalid document tree", e)
        }
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(rootDocId)
        visited.add(rootDocId)
        var directoryCount = 0

        while (queue.isNotEmpty()) {
            if (++directoryCount > MAX_TRAVERSED_DIRECTORIES) {
                throw IOException("Too many directories to search")
            }
            val parentDocId = queue.removeFirst()
            val children = queryContentChildren(treeUri, parentDocId) ?: continue
            for (entry in children) {
                parentCache[contentCacheKey(treeUri, entry.docId)] = parentDocId
            }
            if (children.any { it.docId == targetDocId }) {
                return ContentDirectory(parentDocId, children)
            }
            for (entry in children) {
                if (entry.isDirectory && visited.add(entry.docId)) {
                    queue.add(entry.docId)
                }
            }
        }
        throw FileNotFoundException("Recording no longer exists")
    }

    private sealed interface DeleteTarget {
        data class Local(val file: File) : DeleteTarget
        data class Content(val uri: Uri) : DeleteTarget
        data object Missing : DeleteTarget
    }

    private fun inspectDeleteTarget(uri: Uri): DeleteTarget = when (uri.scheme) {
        ContentResolver.SCHEME_FILE -> {
            val file = try {
                uri.toFile()
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid file URI", e)
            }
            if (isSymbolicLink(file)) throw IOException("Refusing to delete symbolic link")
            if (file.isDirectory) throw IllegalArgumentException("Refusing to delete directory")
            if (!file.exists()) {
                DeleteTarget.Missing
            } else if (!file.isFile) {
                throw IOException("Refusing to delete non-regular file")
            } else {
                DeleteTarget.Local(file)
            }
        }
        ContentResolver.SCHEME_CONTENT -> inspectContentDeleteTarget(uri)
        else -> throw IllegalArgumentException("Unsupported URI scheme")
    }

    private fun inspectContentDeleteTarget(uri: Uri): DeleteTarget {
        val cursor = try {
            contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileNotFoundException) {
            return DeleteTarget.Missing
        } catch (e: SecurityException) {
            throw IOException("No access to document", e)
        } catch (e: Exception) {
            throw IOException("Could not inspect document", e)
        } ?: throw IOException("Provider unavailable")

        cursor.use { c ->
            if (!c.moveToFirst()) return DeleteTarget.Missing
            val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val mimeType = if (mimeIndex >= 0 && !c.isNull(mimeIndex)) {
                c.getString(mimeIndex)
            } else {
                null
            }
            if (mimeType.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)) {
                throw IllegalArgumentException("Refusing to delete directory")
            }
            return DeleteTarget.Content(uri)
        }
    }

    private fun deleteTarget(target: DeleteTarget) {
        when (target) {
            DeleteTarget.Missing -> return
            is DeleteTarget.Local -> {
                val file = target.file
                if (isSymbolicLink(file)) throw IOException("Refusing to delete symbolic link")
                if (file.isDirectory) throw IllegalArgumentException("Refusing to delete directory")
                if (!file.exists()) return
                if (!file.delete()) {
                    if (!file.exists()) return
                    throw IOException("Failed to delete file")
                }
            }
            is DeleteTarget.Content -> {
                try {
                    val deleted = DocumentsContract.deleteDocument(contentResolver, target.uri)
                    if (!deleted) {
                        if (inspectContentDeleteTarget(target.uri) is DeleteTarget.Missing) return
                        throw IOException("Failed to delete document")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: FileNotFoundException) {
                    return
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException("Failed to delete document", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "RecordingsRepository"
        private const val METADATA_SUFFIX = ".json"
        private const val TRANSCRIPT_SUFFIX = ".transcript.txt"
        private const val MAX_TRAVERSAL_DEPTH = 64
        private const val MAX_DIRECTORIES_PER_ROOT = 10_000
        private const val MAX_TRAVERSED_DIRECTORIES = 10_000
        private const val MAX_NAME_BYTES = 255
        private const val MAX_TEXT_CHARS = 1_000_000
        private const val STREAM_SEARCH_BUFFER_CHARS = 8192
        private const val MAX_METADATA_BYTES = 256 * 1024
        private const val MAX_CALL_INFO_CACHE_ENTRIES = 4096

        /**
         * Supported BCR audio extensions mapped to their canonical container MIME type.
         *
         * Extensions are derived the same way as DirectBootMigrationService's format lookup using
         * Format's container MIME types and the MIME compatibility map. The static fallbacks keep
         * recordings visible across OS versions with incomplete MimeTypeMap data (for example,
         * Android 9 and 10) and keep Ogg/Opus recordings visible on Android 9.
         */
        private val AUDIO_EXTENSIONS: Map<String, String> by lazy {
            val bcrMimeTypes = linkedSetOf(
                "audio/ogg",
                "audio/mp4",
                "audio/flac",
                "audio/x-wav",
                "audio/amr-wb",
                "audio/amr",
            )
            runCatching {
                Format.all.mapTo(bcrMimeTypes) { it.mimeTypeContainer }
            }

            val fallbackExtensions = mapOf(
                "audio/ogg" to listOf("ogg", "oga"),
                "audio/mp4" to listOf("m4a"),
                "audio/flac" to listOf("flac"),
                "audio/x-wav" to listOf("wav"),
                "audio/amr-wb" to listOf("awb"),
                "audio/amr" to listOf("amr"),
            )

            val mimeTypeMap = MimeTypeMap.getSingleton()
            buildMap {
                for (mimeType in bcrMimeTypes) {
                    val runtimeExtension = runCatching {
                        mimeTypeMap.getExtensionFromMimeTypeCompat(mimeType)
                    }.getOrNull()
                    if (!runtimeExtension.isNullOrBlank()) {
                        put(runtimeExtension.lowercase(Locale.ROOT), mimeType)
                    }
                    fallbackExtensions[mimeType]?.forEach { extension ->
                        put(extension, mimeType)
                    }
                }
            }
        }

        private fun audioMimeTypeForName(name: String): String? {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.length - 1) return null
            return AUDIO_EXTENSIONS[name.substring(dot + 1).lowercase(Locale.ROOT)]
        }
    }
}
