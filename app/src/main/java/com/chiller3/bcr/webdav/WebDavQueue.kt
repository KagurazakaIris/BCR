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
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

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

    data class Summary(
        val pending: Int,
        val blocked: Int,
        val otherDestination: Int,
        val error: String?,
        val blockedFile: String? = null,
    )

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
    )

    @Serializable
    private data class QueuedFile(val path: String, val name: String, val mimeType: String)

    @Serializable
    private data class Manifest(
        val destination: String,
        val files: List<QueuedFile>,
        val transcriptionRequired: Boolean? = null,
    )

    @Serializable
    private data class Blocked(val reason: String, val remoteName: String?)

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
            changed()
        }
    }

    fun newDraft(deviceProtected: Boolean): Draft? {
        val destination = if (deviceProtected) {
            synchronized(lock) { routing.readOrNull()?.takeIf(String::isNotEmpty) }
        } else {
            readSettings()?.takeIf { it.enabled }?.destination
        } ?: return null
        val root = if (deviceProtected) deviceRoot else credentialRoot
        if (root.mkdirs()) syncDirectory(root.parentFile!!)
        val directory = File(root, "$ACTIVE_DRAFT${UUID.randomUUID()}/$PAYLOAD")
        if (!directory.mkdirs()) throw IOException("Failed to create WebDAV staging directory")
        return Draft(directory, destination)
    }

    fun commit(draft: Draft, attachments: List<Attachment>) {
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
        writeManifest(entry, Manifest(draft.destination, files, required))
        publish(entry, id)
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
        val entry = draft.directory.parentFile!!
        AtomicFile(File(entry, MANIFEST)).delete()
        // A failed move can leave the only local copy in this draft.
        entry.walkBottomUp().filter(File::isDirectory).forEach { it.delete() }
    }

    fun summary(): Summary = synchronized(lock) {
        val destination = readSettings()?.destination
        val entries = entries()
        val manifests = entries.associateWith(::manifest)
        val current = entries.filter { destination != null && manifests[it]?.destination == destination }
        val errors = current.mapNotNull {
            runCatching { File(it, ERROR).readText() }.getOrNull()?.let { text ->
                runCatching { Json.decodeFromString<Blocked>(text) }.getOrElse { Blocked("local", null) }
            }
        }
        val unreadable = manifests.values.count { it == null }
        val error = errors.firstOrNull()
        val missingModel = TranscriptionModel.isTranscriptionEnabled(app) &&
            current.any { manifests[it]?.transcriptionRequired != false } &&
            !TranscriptionModel.isReady(app)
        Summary(current.size + unreadable, errors.size + unreadable,
            entries.size - current.size - unreadable,
            error?.reason ?: "local".takeIf { unreadable != 0 }
                ?: "transcription_model".takeIf { missingModel }, error?.remoteName)
    }

    fun retry() {
        val settings = readSettings()?.takeIf { it.enabled } ?: return
        synchronized(lock) {
            entries().filter { manifest(it)?.destination == settings.destination }
                .forEach { AtomicFile(File(it, ERROR)).delete() }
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
                val error = runCatching { File(entry, ERROR).readText() }.getOrNull()?.let { text ->
                    runCatching { Json.decodeFromString<Blocked>(text) }
                        .getOrElse { Blocked("local", null) }
                }?.reason ?: if (manifest == null) "local" else null
                val verified = File(entry, VERIFIED).exists()
                val required = manifest?.transcriptionRequired ?: ((!verified) &&
                    prefs.transcriptionEnabled)
                if (!required && manifest?.hasTranscript != true) return@mapNotNull null
                val label = manifest?.let { taskLabel(it, id) }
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

    private fun taskLabel(manifest: Manifest, id: String): String? {
        val file = manifest.files.firstOrNull { it.mimeType.startsWith("audio/") }
            ?: manifest.files.firstOrNull() ?: return null
        val name = file.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val suffix = "-$id"
        val stripped = if (base.endsWith(suffix)) base.dropLast(suffix.length) else base
        return (stripped.ifBlank { base } + ext).take(120)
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
                    chunksDone = null,
                    chunksTotal = null,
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
                val label = taskLabel(manifest, entryId)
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
                        )
                    }
                }
                try {
                    val audio = manifest.files.first { it.mimeType.startsWith("audio/") }
                    val source = payload(entry, audio)
                    if (!source.isFile) throw FileNotFoundException()
                    val name = "${audio.name.substringBeforeLast('.')}.transcript.txt"
                    val transcript = QueuedFile(name, name, TranscriptionOutput.MIME_TYPE)
                    val text = transcribe(taskId, source.toUri(), checkpoint, stopped)
                    checkActive()
                    val target = payload(entry, transcript)
                    AtomicFile(target).write(text)
                    syncDirectory(target.parentFile!!)
                    checkActive()
                    synchronized(lock) {
                        writeManifest(entry, manifest.copy(
                            files = manifest.files + transcript, transcriptionRequired = false,
                        ))
                        checkpoint.delete()
                    }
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
                                updatedAt = now,
                            )
                        }
                    }
                    prepared = true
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
                    blockTranscription(entry, checkpoint)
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
                    blockTranscription(entry, checkpoint)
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
                    blockTranscription(entry, checkpoint)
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

    private fun blockTranscription(entry: File, checkpoint: AtomicFile) {
        synchronized(lock) {
            checkpoint.delete()
            AtomicFile(File(entry, ERROR)).write(Json.encodeToString(Blocked("transcription", null)))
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
                            } else {
                                recovered = recoverLocalFiles(entry) || recovered
                            }
                        } catch (_: Exception) {
                            Log.w(TAG, "Could not recover WebDAV draft")
                        }
                    }
                }
                if (recovered) {
                    Notifications(app).notifyWebDav(R.string.webdav_notification_recovered, failed = true)
                }
            } finally {
                schedule()
            }
        }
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
    data class UploadProgress(val fileIndex: Int, val fileCount: Int, val percent: Int?)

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
            if (manifest.transcriptionRequired == true) continue
            val entryId = entry.name.removePrefix(READY)
            val taskId = webDavTaskId(entryId).takeIf { manifest.hasTranscript }
            val label = taskLabel(manifest, entryId)
            var remoteName: String? = null
            var uploadStarted = false
            var taskTerminal = false
            try {
                if (settings != readSettings()) break
                val verified = File(entry, VERIFIED)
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
                        )
                    }
                }
                if (taskId != null) {
                    synchronized(activeUploads) { activeUploads.add(entryId) }
                    uploadStarted = true
                }
                if (AtomicFile(verified).readOrNull() != VERIFIED) {
                    var fileIndex = 0
                    for (file in manifest.files) {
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
                                    fileCount = manifest.files.size,
                                    updatedAt = now,
                                )
                            }
                        }
                        val local = payload(entry, file)
                        if (!local.isFile) throw FileNotFoundException()
                        client.archive(local, file.name, file.mimeType) { percent ->
                            onProgress(UploadProgress(fileIndex, manifest.files.size, percent))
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
                synchronized(lock) {
                    checkActive()
                    if (settings != readSettings()) return DrainResult(retry, archived, blocked)
                    if (AtomicFile(verified).readOrNull() != VERIFIED) {
                        AtomicFile(verified).write(VERIFIED)
                        syncDirectory(entry)
                    }
                    for (file in manifest.files) {
                        val local = payload(entry, file)
                        if (local.exists() && !local.delete()) {
                            throw IOException("Failed to remove verified local file")
                        }
                    }
                    // Keep the verification marker until cleanup of every payload has succeeded.
                    val done = File(entry.parentFile!!, "$DONE${entry.name.removePrefix(READY)}")
                    if (!entry.renameTo(done)) throw IOException("Failed to retire WebDAV entry")
                    done.deleteRecursively()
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
            } catch (e: IOException) {
                try {
                    checkActive()
                } catch (interrupted: InterruptedIOException) {
                    if (taskId != null) markWebDavQueued(taskId, label, TaskStage.WAITING_UPLOAD)
                    taskTerminal = true
                    throw interrupted
                }
                val error = when (e) {
                    is WebDavClient.VerificationFailure -> "verification"
                    is WebDavClient.HttpFailure -> if (e.retryable) null else "http:${e.status}"
                    is SSLHandshakeException, is SSLPeerUnverifiedException -> "tls"
                    is FileNotFoundException -> "local"
                    else -> null
                }
                if (error == null) {
                    retry = true
                    if (taskId != null) markWebDavQueued(taskId, label, TaskStage.WAITING_UPLOAD)
                    taskTerminal = true
                } else {
                    synchronized(lock) {
                        if (settings != readSettings()) return DrainResult(retry, archived, blocked)
                        AtomicFile(File(entry, ERROR)).write(Json.encodeToString(Blocked(error, remoteName)))
                    }
                    blocked = true
                    if (taskId != null) markWebDavFailed(taskId, label, error)
                    taskTerminal = true
                }
            } finally {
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
            Json.decodeFromString<Manifest>(File(entry, MANIFEST).readText())
        }.getOrNull()
    }

    private fun writeManifest(entry: File, manifest: Manifest) {
        AtomicFile(File(entry, MANIFEST)).write(Json.encodeToString(manifest))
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
        manifest.copy(transcriptionRequired = required).also { writeManifest(entry, it) }
    }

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
        private const val TRANSCRIPTION_PROGRESS = "transcription-progress.json"
        private const val VERIFIED = "verified"
        private const val PAYLOAD = "payload"
        private const val UUID_LENGTH = 36
        private val ACTIVE_DRAFT = "$DRAFT${UUID.randomUUID()}-"
        private val lock = Any()
        private val recoveryExecutor = Executors.newSingleThreadExecutor()
        private val version = MutableStateFlow(0L)
        val changes = version.asStateFlow()
        private val activeUploads = mutableSetOf<String>()

        private fun changed() = version.update { it + 1 }
    }
}
