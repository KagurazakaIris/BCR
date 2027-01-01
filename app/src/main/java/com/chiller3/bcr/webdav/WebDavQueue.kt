// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import android.content.Context
import android.net.Uri
import android.os.UserManager
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import androidx.core.net.toUri
import com.chiller3.bcr.Notifications
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.transcription.TaskKind
import com.chiller3.bcr.transcription.TaskStage
import com.chiller3.bcr.transcription.TaskStatus
import com.chiller3.bcr.transcription.TranscriptionJobService
import com.chiller3.bcr.transcription.TranscriptionModel
import com.chiller3.bcr.transcription.TranscriptionOutput
import com.chiller3.bcr.transcription.TranscriptionTasks
import com.chiller3.bcr.transcription.isActive
import com.chiller3.bcr.transcription.webDavTaskId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

private val queueJson = Json { ignoreUnknownKeys = true }

internal class WebDavQueue(context: Context) {
    private val app = context.applicationContext
    private val deviceContext = app.createDeviceProtectedStorageContext()
    private val unlocked: Boolean
        get() = app.getSystemService(UserManager::class.java).isUserUnlocked
    private val credentialRoot: File
        get() = File(app.noBackupFilesDir, "webdav")
    private val deviceRoot: File
        get() = File(deviceContext.noBackupFilesDir, "webdav")
    private val routing: AtomicFile
        get() = AtomicFile(File(deviceContext.noBackupFilesDir, "webdav-route"))
    private val settingsStore: WebDavSettingsStore
        get() = WebDavSettingsStore(app)

    class Draft internal constructor(val directory: File, internal val destination: String)

    data class Attachment(val file: File, val basename: String, val mimeType: String)

    data class TaskSnapshot(
        val id: String,
        val label: String?,
        val transcriptionRequired: Boolean,
        val error: String?,
        val fileCount: Int,
        val checkpointPresent: Boolean,
        val retryable: Boolean,
        val uploadActive: Boolean,
        val sourceUri: String? = null,
        val sourcePath: String? = null,
    )

    @Serializable
    private data class QueuedFile(val path: String, val name: String, val mimeType: String)

    @Serializable
    private data class Manifest(
        val destination: String,
        val files: List<QueuedFile>,
        val transcriptionRequired: Boolean? = null,
        val createdAt: Long? = null,
        val localSaved: Boolean = false,
        val publishLocalTranscript: Boolean = false,
    )

    @Serializable
    private data class Blocked(val reason: String, val remoteName: String?)

    private data class RestoreOutcome(val restored: Boolean, val failure: String?)

    enum class UploadState {
        WAITING_TRANSCRIPTION,
        QUEUED,
        CHECKING,
        UPLOADING,
        RETRYING,
        FAILED,
        PAUSED,
        OTHER_DESTINATION,
        COMPLETED,
    }

    data class UploadSnapshot(
        val id: String,
        val label: String?,
        val createdAt: Long,
        val state: UploadState,
        val error: String?,
        val fileIndex: Int?,
        val fileCount: Int?,
        val percent: Int?,
        val canRetry: Boolean,
        val fileName: String? = null,
    )

    fun readSettings(): WebDavSettings? = synchronized(lock) {
        if (!unlocked) return null
        val settings = settingsStore.read() ?: return null
        settings.copy(enabled = settings.enabled && routing.readOrNull() == settings.destination)
    }

    fun saveSettings(enabled: Boolean, address: String, username: String, password: String) {
        val directory = if (!enabled && address.isBlank()) "" else
            WebDavClient.directory(address).toASCIIString()
        val user = username.trim()
        require(':' !in user && (user.isNotEmpty() || password.isEmpty()))
        val settings = WebDavSettings(enabled, directory, user, password)
        synchronized(lock) {
            // The route is the enable switch for both storage domains. When interrupted, an
            // incomplete configuration is disabled rather than sending to the wrong destination.
            if (!enabled) routing.write("")
            settingsStore.save(settings)
            if (enabled) routing.write(settings.destination)
        }
        if (enabled) {
            retry()
        } else {
            WebDavJobService.cancel(app)
            clearActiveProgress()
            changed()
        }
    }

    fun enabledDeviceDestination(): String? = synchronized(lock) {
        routing.readOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun newUploadCopyDraft(recordedDestination: String? = null): Draft? {
        if (!unlocked) return null
        val destination = recordedDestination
            ?: readSettings()?.takeIf { it.enabled }?.destination ?: return null
        val root = credentialRoot
        if (root.mkdirs()) syncDirectory(root.parentFile!!)
        val directory = File(root, "$ACTIVE_DRAFT${UUID.randomUUID()}/$PAYLOAD")
        if (!directory.mkdirs()) throw IOException("Failed to create WebDAV staging directory")
        val entry = directory.parentFile!!
        try {
            // Persist the upload-copy marker before the caller starts copying any file.
            AtomicFile(File(entry, UPLOAD_COPY)).write("")
            syncDirectory(entry)
        } catch (e: Exception) {
            entry.deleteRecursively()
            throw e
        }
        return Draft(directory, destination)
    }

    fun commit(
        draft: Draft,
        attachments: List<Attachment>,
        localRecording: WebDavLocalRecording,
    ): Boolean {
        require(attachments.isNotEmpty())
        val directory = draft.directory
        val entry = directory.parentFile!!
        val id = entry.name.removePrefix(ACTIVE_DRAFT)
        val files = attachments.map { attachment ->
            val extension = attachment.file.extension
            // Keep the generated basename recognizable, with a per-recording suffix to avoid
            // collisions even when the user's filename template has no timestamp.
            val name = attachment.basename.codePoints().limit(42).toArray()
                .let { String(it, 0, it.size) }
                .replace('/', '_').replace('\\', '_')
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            QueuedFile(attachment.file.relativeTo(directory).path, "$name-$id$suffix",
                attachment.mimeType)
        }
        attachments.asSequence()
            .flatMap {
                generateSequence(it.file.parentFile, File::getParentFile)
                    .takeWhile { parent -> parent.toPath().startsWith(directory.toPath()) }
            }
            .distinct()
            .forEach(::syncDirectory)
        val required = Preferences(app).transcriptionEnabled
        val now = System.currentTimeMillis()
        // Persist the local link before the manifest can become recoverable.
        writeLocalRecording(entry, localRecording)
        writeManifest(entry, Manifest(
            destination = draft.destination,
            files = files,
            transcriptionRequired = required,
            createdAt = now,
            localSaved = true,
        ))
        val uploadCopyMarker = File(entry, UPLOAD_COPY)
        if (uploadCopyMarker.exists()) {
            uploadCopyMarker.delete()
            runCatching { syncDirectory(entry) }
        }
        publish(entry, id)
        return required
    }

    private fun publish(entry: File, id: String) {
        syncDirectory(entry)
        val target = File(entry.parentFile!!, "$READY$id")
        if (!entry.renameTo(target)) throw IOException("Failed to publish WebDAV queue entry")
        // The entry is now visible to workers. Do not fall back to the old path after this point.
        try {
            syncDirectory(target.parentFile!!)
        } catch (_: Exception) {
            Log.w(TAG, "Could not sync WebDAV queue directory")
        }
        changed()
    }

    fun abandon(draft: Draft) {
        draft.directory.parentFile!!.deleteRecursively()
    }

    fun uploadSnapshots(): List<UploadSnapshot> {
        val active = currentActiveProgress()
        return synchronized(lock) {
            if (!unlocked) return emptyList()
            val prefs = runCatching { Preferences(app) }.getOrNull()
            val settings = runCatching { settingsStore.read() }.getOrNull()
            val routingValue = runCatching { routing.readOrNull() }.getOrNull()
            val settingsEnabled = settings != null && settings.enabled &&
                routingValue == settings.destination
            val destination = settings?.destination
            val transcriptionEnabled = runCatching {
                prefs?.transcriptionEnabled ?: false
            }.getOrDefault(false)
            val modelReady by lazy {
                runCatching { TranscriptionModel.isReady(app) }.getOrDefault(false)
            }
            val result = mutableListOf<UploadSnapshot>()
            val entryIds = mutableSetOf<String>()
            for (entry in entries()) {
                val id = entry.name.removePrefix(READY)
                entryIds += id
                val manifest = manifest(entry)
                val verified = File(entry, VERIFIED).exists()
                val blocked = readFailure(entry, ERROR)
                val needsLocalTranscript = manifest != null && needsLocalTranscript(entry, manifest)
                val retry = readFailure(entry, RETRY) ?: readFailure(entry, RESTORE_ERROR)
                    ?: if (needsLocalTranscript) {
                        readFailure(entry, LOCAL_TRANSCRIPT_ERROR)
                            ?: Blocked("local_transcript", null).takeIf { verified }
                    } else {
                        null
                    }
                val localRecording = readLocalRecording(entry)
                val label = manifest?.let { taskLabel(entry, it, id) }
                val createdAt = manifest?.createdAt
                    ?: File(entry, MANIFEST).lastModified().takeIf { it > 0 }
                    ?: entry.lastModified()
                val activeProgress = active[id]
                val required = manifest?.let {
                    it.transcriptionRequired ?: ((!verified) && transcriptionEnabled)
                } ?: false
                val matches = manifest != null && destination != null &&
                    manifest.destination == destination
                val canTranscribe = !required || transcriptionEnabled
                val hasPrimary = manifest?.localSaved == true || localRecording != null
                val waitingForRestore = verified && !hasPrimary && manifest?.files?.any {
                    it.mimeType.startsWith("audio/") &&
                            runCatching { payload(entry, it).isFile }.getOrDefault(false)
                } == true
                val state = when {
                    manifest == null -> UploadState.FAILED
                    !matches -> UploadState.OTHER_DESTINATION
                    blocked != null -> UploadState.FAILED
                    required && !transcriptionEnabled -> UploadState.PAUSED
                    required -> UploadState.WAITING_TRANSCRIPTION
                    verified && !waitingForRestore && retry == null -> UploadState.COMPLETED
                    !settingsEnabled -> UploadState.PAUSED
                    activeProgress != null -> activeProgress.state
                    retry != null -> UploadState.RETRYING
                    waitingForRestore -> UploadState.PAUSED
                    else -> UploadState.QUEUED
                }
                val progress = activeProgress.takeIf {
                    state == UploadState.UPLOADING || state == UploadState.CHECKING
                }
                val failure = if (progress == null) blocked ?: retry else null
                val reason = when {
                    failure != null -> failure.reason
                    manifest == null -> "local"
                    required && !transcriptionEnabled && matches -> "transcription_disabled"
                    state == UploadState.WAITING_TRANSCRIPTION && !modelReady -> "transcription_model"
                    else -> null
                }
                val canRetry = matches && settingsEnabled && canTranscribe &&
                        (state == UploadState.FAILED || state == UploadState.RETRYING)
                val fileIndex = progress?.fileIndex ?: failure?.remoteName?.let { name ->
                    manifest?.files?.indexOfFirst { it.name == name }?.takeIf { it >= 0 }?.plus(1)
                }
                result += UploadSnapshot(
                    id = id,
                    label = label,
                    createdAt = createdAt,
                    state = state,
                    error = reason,
                    fileIndex = fileIndex,
                    fileCount = progress?.fileCount ?: manifest?.files?.size,
                    percent = progress?.percent,
                    canRetry = canRetry,
                    fileName = progress?.fileName ?: failure?.remoteName,
                )
            }
            val history = readCompletedHistory()
                .filterNot { it.id in entryIds }
                .sortedByDescending { it.completedAt }
                .take(MAX_COMPLETED_SNAPSHOTS)
                .map { record ->
                    UploadSnapshot(
                        id = record.id,
                        label = record.label,
                        createdAt = record.createdAt,
                        state = UploadState.COMPLETED,
                        error = null,
                        fileIndex = null,
                        fileCount = record.fileCount,
                        percent = null,
                        canRetry = false,
                    )
                }
            result + history
        }
    }

    fun retry(id: String? = null) {
        if (id == null) {
            val settings = readSettings()?.takeIf { it.enabled } ?: return
            synchronized(lock) {
                entries().filter { manifest(it)?.destination == settings.destination }
                    .forEach {
                        AtomicFile(File(it, ERROR)).delete()
                        AtomicFile(File(it, RETRY)).delete()
                    }
            }
            changed()
            schedule(force = true)
            return
        }
        if (!unlocked) return
        synchronized(lock) {
            val settings = readSettings()?.takeIf { it.enabled } ?: return
            val entry = entries().firstOrNull { it.name.removePrefix(READY) == id } ?: return
            val manifest = manifest(entry) ?: return
            if (manifest.destination != settings.destination) return
            val verified = File(entry, VERIFIED).exists()
            val transcriptionEnabled = Preferences(app).transcriptionEnabled
            val required = manifest.transcriptionRequired
                ?: ((!verified) && transcriptionEnabled)
            if (required && !transcriptionEnabled) return
            AtomicFile(File(entry, ERROR)).delete()
            AtomicFile(File(entry, RETRY)).delete()
        }
        changed()
        schedule(force = true)
    }

    fun schedule(force: Boolean = false) {
        try {
            if (!unlocked) return
            if (TranscriptionModel.isTranscriptionEnabled(app) && hasPendingTranscription() &&
                TranscriptionModel.isReady(app)
            ) {
                TranscriptionJobService.scheduleWebDav(app)
            }
            if (synchronized(lock) { !routing.readOrNull().isNullOrEmpty() } && entries().isNotEmpty()) {
                WebDavJobService.schedule(app, force)
            }
        } catch (_: Exception) {
            Log.w(TAG, "Could not schedule WebDAV queue")
        }
    }

    fun hasPendingTranscription(): Boolean = entries().any { entry ->
        !File(entry, ERROR).exists() && !File(entry, VERIFIED).exists() &&
            manifest(entry)?.let { it.transcriptionRequired != false } == true
    }

    fun pendingLocalTranscriptionUris(): Set<String> = synchronized(lock) {
        entries().mapNotNullTo(mutableSetOf()) { entry ->
            val manifest = manifest(entry) ?: return@mapNotNullTo null
            val needsTranscription = manifest.transcriptionRequired == true && !File(entry, ERROR).exists()
            if (needsTranscription || needsLocalTranscript(entry, manifest)) {
                readLocalRecording(entry)?.uri
            } else {
                null
            }
        }
    }

    fun taskSnapshots(): List<TaskSnapshot> {
        val active = synchronized(activeUploads) { activeUploads.toSet() }
        return synchronized(lock) {
            if (!unlocked) return emptyList()
            val prefs = Preferences(app)
            val settings = runCatching { settingsStore.read() }.getOrNull()
            val routingValue = runCatching { routing.readOrNull() }.getOrNull()
            val settingsEnabled = settings != null && settings.enabled &&
                routingValue == settings.destination
            val currentDestination = settings?.destination
            entries().mapNotNull { entry ->
                val id = entry.name.removePrefix(READY)
                val manifest = manifest(entry)
                val error = readFailure(entry, ERROR)?.reason
                    ?: if (manifest == null) "local" else null
                val verified = File(entry, VERIFIED).exists()
                val localRecording = readLocalRecording(entry)
                val required = manifest?.transcriptionRequired ?: ((!verified) &&
                    prefs.transcriptionEnabled)
                if (!required && manifest?.hasTranscript != true) return@mapNotNull null
                if (manifest != null && error == null && verified && !required &&
                    manifest.localSaved != true && localRecording == null &&
                    manifest.files.any { file ->
                        file.mimeType.startsWith("audio/") &&
                            runCatching { payload(entry, file).isFile }.getOrDefault(false)
                    }
                ) {
                    // Waiting for the legacy local restore; it must not reappear as a new upload.
                    return@mapNotNull null
                }
                val label = manifest?.let { taskLabel(entry, it, id) }
                val matches = manifest != null && currentDestination != null &&
                    manifest.destination == currentDestination
                val retryable = error != null && settingsEnabled && matches &&
                    (!required || prefs.transcriptionEnabled)
                TaskSnapshot(
                    id = id,
                    label = label,
                    transcriptionRequired = required,
                    error = error,
                    fileCount = manifest?.files?.size ?: 0,
                    checkpointPresent = File(entry, TRANSCRIPTION_PROGRESS).isFile,
                    retryable = retryable,
                    uploadActive = id in active,
                    sourceUri = localRecording?.uri,
                    sourcePath = localRecording?.path,
                )
            }
        }
    }

    fun readTranscriptionCheckpointChunks(entryId: String): Int? = synchronized(lock) {
        if (!unlocked) return null
        val entry = entries().firstOrNull { it.name.removePrefix(READY) == entryId }
            ?: return null
        return readCheckpointChunks(File(entry, TRANSCRIPTION_PROGRESS))
    }

    private fun readCheckpointChunks(file: File): Int? = try {
        val text = file.readText(Charsets.UTF_8)
        JSONObject(text).optInt("chunks", 0).takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }

    private val Manifest.hasTranscript: Boolean
        get() = files.any {
            it.mimeType == TranscriptionOutput.MIME_TYPE && it.name.endsWith(".transcript.txt")
        }

    private fun taskLabel(entry: File, manifest: Manifest, id: String): String? {
        val file = manifest.files.firstOrNull { it.mimeType.startsWith("audio/") }
            ?: manifest.files.firstOrNull()
        val localPath = readLocalRecording(entry)?.path
        return webDavLabel(localPath, file?.name, id)
    }

    private fun markWebDavQueued(
        taskId: String,
        label: String?,
        stage: TaskStage,
        chunks: Int? = null,
    ) {
        val now = System.currentTimeMillis()
        TranscriptionTasks.modifyExisting(app, taskId, skipIfCancelled = true) { current ->
            if (current.status == TaskStatus.CANCELLED || current.status == TaskStatus.COMPLETED) {
                current
            } else {
                current.copy(
                    status = TaskStatus.QUEUED,
                    stage = stage,
                    errorCode = null,
                    finishedAt = null,
                    startedAt = null,
                    chunksDone = chunks ?: current.chunksDone,
                    chunksTotal = if (stage == TaskStage.WAITING_TRANSCRIPTION) {
                        current.chunksTotal
                    } else {
                        null
                    },
                    chunkIndex = null,
                    decodedSamples = null,
                    totalSamples = null,
                    fileIndex = null,
                    fileCount = null,
                    label = current.label ?: label,
                    updatedAt = now,
                )
            }
        }
    }

    private fun markWebDavFailed(taskId: String, label: String?, error: String) {
        val now = System.currentTimeMillis()
        TranscriptionTasks.modify(app, taskId, TaskKind.WEBDAV, defaultLabel = label) { current ->
            if (current.status == TaskStatus.CANCELLED || current.status == TaskStatus.COMPLETED) {
                current
            } else {
                current.copy(
                    status = TaskStatus.FAILED,
                    stage = null,
                    errorCode = error,
                    finishedAt = now,
                    updatedAt = now,
                    chunkIndex = null,
                    decodedSamples = null,
                    fileIndex = null,
                    fileCount = null,
                    label = current.label ?: label,
                )
            }
        }
    }

    fun prepareTranscripts(
        stopped: () -> Boolean,
        transcribe: (taskId: String, Uri, AtomicFile, () -> Boolean) -> String,
    ) {
        fun checkActive() {
            if (stopped()) throw InterruptedIOException()
        }

        var prepared = false
        var blocked = false
        try {
            for (entry in entries()) {
                checkActive()
                if (File(entry, ERROR).exists()) continue
                val manifest = uploadManifest(entry) ?: continue
                if (manifest.transcriptionRequired != true) continue
                val checkpoint = AtomicFile(File(entry, TRANSCRIPTION_PROGRESS))
                val entryId = entry.name.removePrefix(READY)
                val taskId = webDavTaskId(entryId)
                val localRecording = readLocalRecording(entry)
                val label = taskLabel(entry, manifest, entryId)
                val startedAt = System.currentTimeMillis()
                TranscriptionTasks.modify(
                    app,
                    taskId,
                    TaskKind.WEBDAV,
                    defaultLabel = label,
                ) { current ->
                    if (current.status == TaskStatus.CANCELLED) {
                        current
                    } else {
                        current.copy(
                            status = TaskStatus.RUNNING,
                            stage = TaskStage.PREPARING,
                            errorCode = null,
                            startedAt = current.startedAt ?: startedAt,
                            finishedAt = null,
                            updatedAt = startedAt,
                            label = current.label ?: label,
                            chunkIndex = null,
                            decodedSamples = null,
                            totalSamples = null,
                            fileIndex = null,
                            fileCount = null,
                            sourceUri = localRecording?.uri ?: current.sourceUri,
                            sourcePath = localRecording?.path ?: current.sourcePath,
                        )
                    }
                }
                try {
                    val audio = manifest.files.first { it.mimeType.startsWith("audio/") }
                    val source = payload(entry, audio)
                    if (!source.isFile) throw FileNotFoundException()
                    val name = "${audio.name.substringBeforeLast('.')}.transcript.txt"
                    val transcript = QueuedFile(name, name, TranscriptionOutput.MIME_TYPE)
                    val existing = runCatching {
                        localRecording?.existingTranscript(app)?.takeIf { it.isNotBlank() }
                    }.getOrNull()
                    val text = existing ?: transcribe(taskId, source.toUri(), checkpoint, stopped)
                    checkActive()
                    val target = payload(entry, transcript)
                    AtomicFile(target).write(text)
                    syncDirectory(target.parentFile!!)
                    checkActive()
                    val updatedManifest = manifest.copy(
                        files = manifest.files + transcript,
                        transcriptionRequired = false,
                        publishLocalTranscript = existing == null,
                    )
                    synchronized(lock) {
                        writeManifest(entry, updatedManifest)
                        checkpoint.delete()
                    }
                    prepared = true
                    syncLocalTranscript(entry, updatedManifest) {}
                    val publishTarget = localRecording ?: readLocalRecording(entry)
                    TranscriptionTasks.modifyExisting(app, taskId, skipIfCancelled = true) { current ->
                        if (!current.isActive || current.stage == TaskStage.UPLOADING) {
                            current
                        } else {
                            val now = System.currentTimeMillis()
                            current.copy(
                                status = TaskStatus.QUEUED,
                                stage = TaskStage.WAITING_UPLOAD,
                                errorCode = null,
                                finishedAt = null,
                                startedAt = null,
                                chunksDone = null,
                                chunksTotal = null,
                                chunkIndex = null,
                                decodedSamples = null,
                                totalSamples = null,
                                fileIndex = null,
                                fileCount = null,
                                label = current.label ?: label,
                                sourceUri = publishTarget?.uri ?: current.sourceUri,
                                sourcePath = publishTarget?.path ?: current.sourcePath,
                                updatedAt = now,
                            )
                        }
                    }
                } catch (e: InterruptedIOException) {
                    if (stopped()) {
                        markWebDavQueued(
                            taskId,
                            label,
                            TaskStage.WAITING_TRANSCRIPTION,
                            readCheckpointChunks(File(entry, TRANSCRIPTION_PROGRESS)),
                        )
                        throw e
                    }
                    blockTranscription(entry)
                    markWebDavFailed(taskId, label, "transcription")
                    blocked = true
                } catch (_: Exception) {
                    try {
                        checkActive()
                    } catch (interrupted: InterruptedIOException) {
                        markWebDavQueued(
                            taskId,
                            label,
                            TaskStage.WAITING_TRANSCRIPTION,
                            readCheckpointChunks(File(entry, TRANSCRIPTION_PROGRESS)),
                        )
                        throw interrupted
                    }
                    blockTranscription(entry)
                    markWebDavFailed(taskId, label, "transcription")
                    blocked = true
                } catch (_: LinkageError) {
                    try {
                        checkActive()
                    } catch (interrupted: InterruptedIOException) {
                        markWebDavQueued(
                            taskId,
                            label,
                            TaskStage.WAITING_TRANSCRIPTION,
                            readCheckpointChunks(File(entry, TRANSCRIPTION_PROGRESS)),
                        )
                        throw interrupted
                    }
                    blockTranscription(entry)
                    markWebDavFailed(taskId, label, "transcription")
                    blocked = true
                }
            }
        } finally {
            if (prepared) schedule()
            if (prepared || blocked) changed()
            if (blocked) Notifications(app).notifyWebDav(R.string.webdav_notification_failure, failed = true)
        }
    }

    private fun blockTranscription(entry: File) {
        synchronized(lock) {
            AtomicFile(File(entry, ERROR)).write(queueJson.encodeToString(Blocked("transcription", null)))
        }
    }

    private fun needsLocalTranscript(entry: File, manifest: Manifest): Boolean =
        manifest.publishLocalTranscript && !File(entry, LOCAL_TRANSCRIPT_PUBLISHED).exists()

    /** Keep the staged transcript available if a temporary local error prevents publishing it. */
    private fun syncLocalTranscript(
        entry: File,
        manifest: Manifest,
        checkActive: () -> Unit,
    ): Boolean {
        if (!needsLocalTranscript(entry, manifest)) return true
        val local = readLocalRecording(entry) ?: return !manifest.localSaved
        val transcript = manifest.files.first {
            it.mimeType == TranscriptionOutput.MIME_TYPE && it.name.endsWith(".transcript.txt")
        }
        val error = AtomicFile(File(entry, LOCAL_TRANSCRIPT_ERROR))
        return try {
            synchronized(localTranscriptLock) {
                // The transcription worker runs in a different process from upload/cleanup.
                RandomAccessFile(File(entry, LOCAL_TRANSCRIPT_LOCK), "rw").use { lockFile ->
                    lockFile.channel.lock().use {
                        if (needsLocalTranscript(entry, manifest)) {
                            checkActive()
                            local.publishTranscript(app, payload(entry, transcript).readText()) {
                                checkActive()
                                false
                            }
                            AtomicFile(File(entry, LOCAL_TRANSCRIPT_PUBLISHED)).write("")
                        }
                        error.delete()
                    }
                }
            }
            true
        } catch (e: Exception) {
            checkActive()
            if (!entry.isDirectory) return true
            Log.w(TAG, "Could not save the local transcript (${e.javaClass.simpleName})")
            runCatching {
                error.write(queueJson.encodeToString(Blocked("local_transcript", transcript.name)))
            }
            false
        }
    }

    fun recoverAfterStartup() {
        if (!unlocked) return
        recoveryExecutor.execute {
            try {
                var recovered = false
                for (root in roots()) {
                    root.listFiles { file -> file.isDirectory && file.name.startsWith(DONE) }
                        ?.forEach { it.deleteRecursively() }
                    val drafts = root.listFiles { file ->
                        file.isDirectory && file.name.startsWith(DRAFT) &&
                                !file.name.startsWith(ACTIVE_DRAFT)
                    }.orEmpty()
                    for (entry in drafts) {
                        try {
                            val manifest = manifest(entry)
                            if (manifest != null && manifest.files.isNotEmpty() &&
                                manifest.files.all { payload(entry, it).isFile }) {
                                // The prior process finished local staging before it was stopped.
                                publish(entry, entry.name.takeLast(UUID_LENGTH))
                            } else if (File(entry, UPLOAD_COPY).exists() ||
                                File(entry, LOCAL_RECORDING).exists()) {
                                // The original recording is already in local storage. Never keep a
                                // partial duplicate upload copy.
                                entry.deleteRecursively()
                            } else {
                                recovered = recoverLocalFiles(entry) || recovered
                            }
                        } catch (_: Exception) {
                            Log.w(TAG, "Could not recover WebDAV draft")
                        }
                    }
                }
                var restoreUpdated = false
                for (entry in entries()) {
                    val outcome = restoreLegacyEntry(entry)
                    if (recordRestoreOutcome(entry, outcome)) restoreUpdated = true
                    manifest(entry)?.takeIf { needsLocalTranscript(entry, it) }?.let {
                        syncLocalTranscript(entry, it) {}
                        restoreUpdated = true
                    }
                }
                if (restoreUpdated) changed()
                if (recovered) {
                    Notifications(app).notifyWebDav(R.string.webdav_notification_recovered, failed = true)
                }
            } finally {
                schedule()
            }
        }
    }

    private fun restoreLegacyEntry(entry: File): RestoreOutcome {
        val entryId = entry.name.removePrefix(READY)
        val initial = synchronized(lock) {
            if (entryId in restoringEntries || readLocalRecording(entry) != null) {
                return RestoreOutcome(false, null)
            }
            val manifest = manifest(entry) ?: return RestoreOutcome(false, null)
            if (manifest.localSaved) {
                return RestoreOutcome(false, null)
            }
            val audio = manifest.files.firstOrNull { it.mimeType.startsWith("audio/") }
                ?: return RestoreOutcome(false, null)
            val audioFile = runCatching { payload(entry, audio) }.getOrNull()
                ?: return RestoreOutcome(false, null)
            if (!audioFile.isFile) return RestoreOutcome(false, null)
            restoringEntries.add(entryId)
            manifest to audio
        }
        val (manifest, audio) = initial
        try {
            val files = manifest.files.mapNotNull { queued ->
                val file = runCatching { payload(entry, queued) }.getOrNull()
                    ?: return@mapNotNull null
                if (file.isFile) file to queued.mimeType else null
            }
            if (files.none { it.second.startsWith("audio/") }) {
                return RestoreOutcome(false, "local")
            }
            val metadata = manifest.files.firstOrNull { queued ->
                val mime = queued.mimeType.substringBefore(';').trim()
                mime.equals("application/json", ignoreCase = true) ||
                    mime.endsWith("+json", ignoreCase = true) ||
                    queued.name.endsWith(".json", ignoreCase = true)
            }
            val finalPath = metadata?.path?.let(::legacyRestorePathOrNull)
                ?: legacyRestorePath(audio.path, audio.name)
            val recording = LegacyWebDavRecording.restore(app, entryId, files, finalPath)
            synchronized(lock) {
                writeLocalRecording(entry, recording)
            }
            return RestoreOutcome(true, null)
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore legacy WebDAV recording (${e.javaClass.simpleName})")
            return RestoreOutcome(false, classifyWebDavFailure(e, localOperation = true).reason)
        } catch (_: LinkageError) {
            Log.w(TAG, "Could not restore legacy WebDAV recording")
            return RestoreOutcome(false, "local")
        } finally {
            synchronized(lock) { restoringEntries.remove(entryId) }
        }
    }

    private fun recordRestoreOutcome(entry: File, outcome: RestoreOutcome): Boolean {
        if (outcome.restored) {
            synchronized(lock) {
                runCatching {
                    AtomicFile(File(entry, RESTORE_ERROR)).delete()
                    syncDirectory(entry)
                }
            }
            return true
        }
        val reason = outcome.failure ?: return false
        val remoteName = manifest(entry)?.files
            ?.firstOrNull { it.mimeType.startsWith("audio/") }?.name
        synchronized(lock) {
            runCatching {
                AtomicFile(File(entry, RESTORE_ERROR)).write(
                    queueJson.encodeToString(Blocked(reason, remoteName)))
                syncDirectory(entry)
            }
        }
        return true
    }

    private fun recoverLocalFiles(entry: File): Boolean {
        val source = File(entry, PAYLOAD)
        val files = source.walkTopDown().filter(File::isFile).toList()
        if (files.isNotEmpty()) {
            val local = app.getExternalFilesDir(null) ?: return false
            val target = File(local, "WebDAV recovery/${entry.name.takeLast(UUID_LENGTH)}")
            for (file in files) {
                var dest = File(target, file.relativeTo(source).path)
                if (!dest.parentFile!!.isDirectory && !dest.parentFile!!.mkdirs()) {
                    throw IOException("Cannot create local recovery directory")
                }
                val staging = Files.createTempFile(dest.parentFile!!.toPath(), ".recover-", ".tmp").toFile()
                try {
                    staging.outputStream().use { output ->
                        file.inputStream().use { it.copyTo(output) }
                        output.fd.sync()
                    }
                    // A failed recovery leaves the source intact. Recover only to local storage.
                    if (dest.exists()) {
                        dest = File(dest.parentFile, "${UUID.randomUUID()}-${dest.name}")
                    }
                    Files.move(staging.toPath(), dest.toPath())
                    syncDirectory(dest.parentFile!!)
                    if (!file.delete()) throw IOException("Cannot remove recovered draft file")
                } finally {
                    staging.delete()
                }
            }
        }
        entry.deleteRecursively()
        return files.isNotEmpty()
    }

    data class DrainResult(val retry: Boolean, val archived: Boolean, val blocked: Boolean)
    data class UploadProgress(
        val entryId: String,
        val fileIndex: Int,
        val fileCount: Int,
        val percent: Int?,
    )

    fun drain(
        connect: (URL) -> HttpURLConnection,
        checkActive: () -> Unit,
        onProgress: (UploadProgress) -> Unit,
    ): DrainResult {
        val settings = try {
            readSettings()?.takeIf { it.enabled }
        } catch (_: Exception) {
            return DrainResult(retry = false, archived = false, blocked = true)
        } ?: return DrainResult(retry = false, archived = false, blocked = false)
        val client = WebDavClient(WebDavClient.directory(settings.address),
            settings.username, settings.password, connect, checkActive)
        var retry = false
        var archived = false
        var blocked = false
        for (entry in entries()) {
            checkActive()
            val manifest = uploadManifest(entry) ?: continue
            if (manifest.destination != settings.destination || File(entry, ERROR).exists()) {
                continue
            }
            val restoreOutcome = restoreLegacyEntry(entry)
            if (recordRestoreOutcome(entry, restoreOutcome)) changed()
            if (manifest.transcriptionRequired == true) continue
            val entryId = entry.name.removePrefix(READY)
            val taskId = webDavTaskId(entryId).takeIf { manifest.hasTranscript }
            val localRecording = readLocalRecording(entry)
            val label = taskLabel(entry, manifest, entryId)
            val verified = File(entry, VERIFIED)
            val wasVerified = AtomicFile(verified).readOrNull() == VERIFIED
            val audio = manifest.files.firstOrNull { it.mimeType.startsWith("audio/") }
            val audioExtant = audio?.let { queued ->
                runCatching { payload(entry, queued).isFile }.getOrDefault(false)
            } ?: false
            var remoteName: String? = null
            var uploadStarted = false
            var taskTerminal = false
            var progressActive = false
            var localOperation = false
            try {
                if (settings != readSettings()) break
                val startedAt = System.currentTimeMillis()
                if (taskId != null) TranscriptionTasks.modify(app, taskId, TaskKind.WEBDAV, defaultLabel = label) { current ->
                    if (current.status == TaskStatus.CANCELLED) {
                        current
                    } else {
                        current.copy(
                            status = TaskStatus.RUNNING,
                            stage = TaskStage.UPLOADING,
                            errorCode = null,
                            startedAt = current.startedAt ?: startedAt,
                            finishedAt = null,
                            updatedAt = startedAt,
                            label = current.label ?: label,
                            chunksDone = null,
                            chunksTotal = null,
                            chunkIndex = null,
                            decodedSamples = null,
                            totalSamples = null,
                            fileIndex = if (manifest.files.isEmpty()) null else 1,
                            fileCount = manifest.files.size,
                            sourceUri = localRecording?.uri ?: current.sourceUri,
                            sourcePath = localRecording?.path ?: current.sourcePath,
                        )
                    }
                }
                if (taskId != null) {
                    synchronized(activeUploads) { activeUploads.add(entryId) }
                    uploadStarted = true
                }
                if (!wasVerified) {
                    val fileCount = manifest.files.size
                    publishActiveProgress(
                        entryId,
                        UploadState.CHECKING,
                        1.takeIf { fileCount > 0 },
                        fileCount,
                        null,
                        manifest.files.firstOrNull()?.name,
                        force = true,
                    )
                    progressActive = true
                    var fileIndex = 0
                    for (file in manifest.files) {
                        checkActive()
                        if (settings != readSettings()) return DrainResult(retry, archived, blocked)
                        remoteName = file.name
                        fileIndex++
                        val now = System.currentTimeMillis()
                        if (taskId != null) TranscriptionTasks.modifyExisting(app, taskId, skipIfCancelled = true) { current ->
                            if (current.status == TaskStatus.CANCELLED) {
                                current
                            } else {
                                current.copy(
                                    status = TaskStatus.RUNNING,
                                    stage = TaskStage.UPLOADING,
                                    errorCode = null,
                                    fileIndex = fileIndex,
                                    fileCount = fileCount,
                                    updatedAt = now,
                                )
                            }
                        }
                        val local = payload(entry, file)
                        if (!local.isFile) throw FileNotFoundException()
                        publishActiveProgress(
                            entryId,
                            UploadState.CHECKING,
                            fileIndex,
                            fileCount,
                            null,
                            file.name,
                            force = true,
                        )
                        client.archive(local, file.name, file.mimeType) { percent ->
                            checkActive()
                            publishActiveProgress(
                                entryId,
                                if (percent == null) UploadState.CHECKING else UploadState.UPLOADING,
                                fileIndex,
                                fileCount,
                                percent,
                                file.name,
                            )
                            onProgress(UploadProgress(entryId, fileIndex, fileCount, percent))
                        }
                    }
                } else if (taskId != null) {
                    val now = System.currentTimeMillis()
                    TranscriptionTasks.modifyExisting(app, taskId, skipIfCancelled = true) { current ->
                        if (current.status == TaskStatus.CANCELLED) {
                            current
                        } else {
                            current.copy(
                                status = TaskStatus.RUNNING,
                                stage = TaskStage.UPLOADING,
                                errorCode = null,
                                fileIndex = manifest.files.size.coerceAtLeast(1),
                                fileCount = manifest.files.size,
                                updatedAt = now,
                            )
                        }
                    }
                }
                localOperation = true
                val transcriptPublished = syncLocalTranscript(entry, manifest, checkActive)
                synchronized(lock) {
                    checkActive()
                    if (settings != readSettings()) return DrainResult(retry, archived, blocked)
                    if (AtomicFile(verified).readOrNull() != VERIFIED) {
                        AtomicFile(verified).write(VERIFIED)
                        syncDirectory(entry)
                    }
                    val localRecordingNow = readLocalRecording(entry)
                    val hasPrimary = manifest.localSaved == true || localRecordingNow != null
                    val restoring = entryId in restoringEntries
                    val allowCleanup = transcriptPublished && !restoring && (hasPrimary || !audioExtant)
                    if (allowCleanup) {
                        for (file in manifest.files) {
                            val local = payload(entry, file)
                            if (local.exists() && !local.delete()) {
                                throw IOException("Failed to remove verified local file")
                            }
                        }
                        recordCompleted(entry, entryId, label, manifest)
                        // Keep the verification marker until cleanup of every payload has succeeded.
                        val done = File(entry.parentFile!!, "$DONE${entry.name.removePrefix(READY)}")
                        if (!entry.renameTo(done)) throw IOException("Failed to retire WebDAV entry")
                        done.deleteRecursively()
                    } else {
                        AtomicFile(File(entry, RETRY)).delete()
                        retry = true
                    }
                    archived = true
                }
                val finishedAt = System.currentTimeMillis()
                if (taskId != null) TranscriptionTasks.modifyExisting(app, taskId, skipIfCancelled = true) { current ->
                    if (current.status == TaskStatus.CANCELLED) {
                        current
                    } else {
                        current.copy(
                            status = TaskStatus.COMPLETED,
                            stage = TaskStage.DONE,
                            errorCode = null,
                            finishedAt = finishedAt,
                            updatedAt = finishedAt,
                            chunkIndex = null,
                            decodedSamples = null,
                            fileIndex = null,
                            fileCount = null,
                        )
                    }
                }
                taskTerminal = true
            } catch (e: Exception) {
                try {
                    checkActive()
                } catch (interrupted: InterruptedIOException) {
                    if (taskId != null) markWebDavQueued(taskId, label, TaskStage.WAITING_UPLOAD)
                    taskTerminal = true
                    throw interrupted
                }
                val failure = classifyWebDavFailure(e, localOperation)
                if (failure.retryable) {
                    retry = true
                    synchronized(lock) {
                        if (settings == readSettings()) {
                            runCatching {
                                AtomicFile(File(entry, RETRY)).write(
                                    queueJson.encodeToString(Blocked(failure.reason, remoteName)))
                                syncDirectory(entry)
                            }
                        }
                    }
                    if (taskId != null) markWebDavQueued(taskId, label, TaskStage.WAITING_UPLOAD)
                    taskTerminal = true
                } else {
                    synchronized(lock) {
                        if (settings != readSettings()) return DrainResult(retry, archived, blocked)
                        AtomicFile(File(entry, ERROR)).write(
                            queueJson.encodeToString(Blocked(failure.reason, remoteName)))
                        AtomicFile(File(entry, RETRY)).delete()
                    }
                    blocked = true
                    if (taskId != null) markWebDavFailed(taskId, label, failure.reason)
                    taskTerminal = true
                }
            } finally {
                if (progressActive) {
                    removeActiveProgress(entryId)
                    progressActive = false
                }
                if (uploadStarted && taskId != null) {
                    synchronized(activeUploads) { activeUploads.remove(entryId) }
                    if (!taskTerminal) {
                        markWebDavQueued(taskId, label, TaskStage.WAITING_UPLOAD)
                    }
                }
                changed()
            }
        }
        return DrainResult(retry, archived, blocked)
    }

    private fun entries(): List<File> = if (unlocked) {
        roots().flatMap { root ->
            root.listFiles { file -> file.isDirectory && file.name.startsWith(READY) }.orEmpty().toList()
        }.sortedBy(File::lastModified)
    } else {
        emptyList()
    }

    private fun roots() = listOf(credentialRoot, deviceRoot)

    private fun manifest(entry: File): Manifest? = synchronized(lock) {
        runCatching {
            queueJson.decodeFromString<Manifest>(File(entry, MANIFEST).readText())
        }.getOrNull()
    }

    private fun writeManifest(entry: File, manifest: Manifest) {
        AtomicFile(File(entry, MANIFEST)).write(queueJson.encodeToString(manifest))
        try {
            syncDirectory(entry)
        } catch (_: Exception) {
            Log.w(TAG, "Could not sync WebDAV manifest directory")
        }
    }

    private fun uploadManifest(entry: File): Manifest? = synchronized(lock) {
        val manifest = manifest(entry) ?: return null
        if (manifest.transcriptionRequired != null) return manifest
        // Resolve entries from older versions before either worker can process them.
        val required = !File(entry, VERIFIED).exists() && Preferences(app).transcriptionEnabled
        return manifest.copy(transcriptionRequired = required).also { writeManifest(entry, it) }
    }

    private fun readFailure(entry: File, name: String): Blocked? {
        val text = runCatching {
            AtomicFile(File(entry, name)).readOrNull()
        }.getOrNull() ?: return null
        return runCatching {
            queueJson.decodeFromString<Blocked>(text)
        }.getOrElse { Blocked("local", null) }
    }

    private fun readLocalRecording(entry: File): WebDavLocalRecording? {
        val text = runCatching {
            AtomicFile(File(entry, LOCAL_RECORDING)).readOrNull()
        }.getOrNull() ?: return null
        return runCatching {
            val json = JSONObject(text)
            if (!json.has("uri") || !json.has("path")) return null
            WebDavLocalRecording(json.getString("uri"), json.getString("path"))
        }.getOrNull()
    }

    private fun writeLocalRecording(entry: File, recording: WebDavLocalRecording) {
        val text = JSONObject()
            .put("uri", recording.uri)
            .put("path", recording.path)
            .toString()
        AtomicFile(File(entry, LOCAL_RECORDING)).write(text)
        syncDirectory(entry)
    }

    private fun recordCompleted(
        entry: File,
        id: String,
        label: String?,
        manifest: Manifest,
    ) {
        val root = roots().firstOrNull { home ->
            entry.toPath().startsWith(home.toPath())
        } ?: entry.parentFile!!
        val createdAt = manifest.createdAt
            ?: File(entry, MANIFEST).lastModified().takeIf { it > 0 }
            ?: entry.lastModified()
        val record = WebDavCompletedRecord(
            id = id,
            label = label,
            createdAt = createdAt,
            completedAt = System.currentTimeMillis(),
            fileCount = manifest.files.size,
        )
        val updated = addCompletedRecord(
            readCompletedHistory(root),
            record,
            MAX_COMPLETED_SNAPSHOTS,
        )
        AtomicFile(File(root, HISTORY)).write(queueJson.encodeToString(updated))
        try {
            syncDirectory(root)
        } catch (_: Exception) {
            Log.w(TAG, "Could not sync WebDAV history directory")
        }
    }

    private fun readCompletedHistory(root: File): List<WebDavCompletedRecord> {
        val text = runCatching {
            AtomicFile(File(root, HISTORY)).readOrNull()
        }.getOrNull() ?: return emptyList()
        return runCatching {
            queueJson.decodeFromString<List<WebDavCompletedRecord>>(text)
        }.getOrElse { emptyList() }
    }

    private fun readCompletedHistory(): List<WebDavCompletedRecord> =
        roots().flatMap(::readCompletedHistory)

    private fun payload(entry: File, file: QueuedFile): File {
        val root = File(entry, PAYLOAD).canonicalFile
        val payload = File(root, file.path).canonicalFile
        check(payload != root && payload.toPath().startsWith(root.toPath()))
        return payload
    }

    private fun AtomicFile.readOrNull(): String? = try {
        readFully().decodeToString()
    } catch (_: FileNotFoundException) {
        null
    }

    private fun AtomicFile.write(text: String) {
        val output = startWrite()
        try {
            output.write(text.encodeToByteArray())
            output.fd.sync()
            finishWrite(output)
        } catch (e: Exception) {
            failWrite(output)
            throw e
        }
        if (readOrNull() != text) throw IOException("Failed to persist WebDAV queue state")
    }

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    companion object {
        private const val TAG = "WebDavQueue"
        private const val DRAFT = "draft-"
        private const val READY = "ready-"
        private const val DONE = "done-"
        private const val MANIFEST = "manifest.json"
        private const val ERROR = "blocked"
        private const val RETRY = "retrying"
        private const val RESTORE_ERROR = "restore-error"
        private const val LOCAL_TRANSCRIPT_ERROR = "local-transcript-error"
        private const val LOCAL_TRANSCRIPT_LOCK = "local-transcript-lock"
        private const val LOCAL_TRANSCRIPT_PUBLISHED = "local-transcript-published"
        private const val LOCAL_RECORDING = "local-recording.json"
        private const val UPLOAD_COPY = "upload-copy"
        private const val HISTORY = "history.json"
        private const val TRANSCRIPTION_PROGRESS = "transcription-progress.json"
        private const val VERIFIED = "verified"
        private const val PAYLOAD = "payload"
        private const val UUID_LENGTH = 36
        private const val MAX_COMPLETED_SNAPSHOTS = 20
        private const val PROGRESS_PUBLISH_INTERVAL_MS = 500L
        private val ACTIVE_DRAFT = "$DRAFT${UUID.randomUUID()}-"
        private val lock = Any()
        private val recoveryExecutor = Executors.newSingleThreadExecutor()
        private val version = MutableStateFlow(0L)
        val changes = version.asStateFlow()
        private val activeUploads = mutableSetOf<String>()
        private val restoringEntries = mutableSetOf<String>()
        private val localTranscriptLock = Any()
        private val progressLock = Any()
        private val activeProgress = mutableMapOf<String, ActiveProgress>()
        private var lastProgressPublished = 0L

        private data class ActiveProgress(
            val state: UploadState,
            val fileIndex: Int?,
            val fileCount: Int?,
            val percent: Int?,
            val fileName: String?,
        )

        private fun changed() = version.update { it + 1 }

        private fun currentActiveProgress(): Map<String, ActiveProgress> =
            synchronized(progressLock) { activeProgress.toMap() }

        private fun publishActiveProgress(
            id: String,
            state: UploadState,
            fileIndex: Int?,
            fileCount: Int?,
            percent: Int?,
            fileName: String?,
            force: Boolean = false,
        ) {
            val now = System.currentTimeMillis()
            var notify = force
            synchronized(progressLock) {
                val previous = activeProgress[id]
                activeProgress[id] = ActiveProgress(state, fileIndex, fileCount, percent, fileName)
                val transition = previous == null || previous.state != state ||
                    previous.fileIndex != fileIndex || previous.fileName != fileName
                if (notify || transition || percent == null ||
                    now - lastProgressPublished >= PROGRESS_PUBLISH_INTERVAL_MS
                ) {
                    lastProgressPublished = now
                    notify = true
                }
            }
            if (notify) changed()
        }

        private fun removeActiveProgress(id: String) {
            synchronized(progressLock) { activeProgress.remove(id) }
        }

        internal fun clearActiveProgress(entryId: String? = null) {
            if (entryId != null) {
                removeActiveProgress(entryId)
                synchronized(activeUploads) { activeUploads.remove(entryId) }
                changed()
                return
            }
            var hadActive = false
            synchronized(progressLock) {
                if (activeProgress.isNotEmpty()) {
                    hadActive = true
                    activeProgress.clear()
                }
                lastProgressPublished = 0L
            }
            synchronized(activeUploads) {
                if (activeUploads.isNotEmpty()) {
                    hadActive = true
                    activeUploads.clear()
                }
            }
            if (hadActive) changed()
        }
    }
}
