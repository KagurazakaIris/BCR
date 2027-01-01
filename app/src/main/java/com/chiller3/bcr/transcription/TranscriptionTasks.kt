/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import android.app.ActivityManager
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.UserManager
import android.util.AtomicFile
import android.util.Log
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.webdav.WebDavQueue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile

internal const val TRANSCRIPTION_URI_EXTRA = "uri"
internal const val TRANSCRIPTION_PATH_EXTRA = "path"
internal const val TRANSCRIPTION_MANUAL_EXTRA = "manual"
internal const val TRANSCRIPTION_OVERWRITE_EXTRA = "overwrite"

/** Keep a bounded number of local jobs registered with JobScheduler; the rest wait durably. */
internal const val MAX_PENDING_LOCAL_JOBS = 24

internal fun localTaskId(jobId: Int): String = "local:$jobId"
internal fun webDavTaskId(entryId: String): String = "webdav:$entryId"

internal fun transcriptionCheckpointDir(context: Context): File =
    File(context.cacheDir, "transcription")

internal fun transcriptionCheckpoint(context: Context, jobId: Int): AtomicFile =
    AtomicFile(File(transcriptionCheckpointDir(context), "$jobId.json"))

internal data class LocalCheckpoint(
    val chunks: Int,
    val text: String,
    val modelKey: String? = null,
    val sourceUri: String? = null,
    val sourceSize: Long? = null,
    val sourceModified: Long? = null,
)

@Serializable
private data class LocalCheckpointJson(
    val chunks: Int? = null,
    val text: String? = null,
    val modelKey: String? = null,
    val sourceUri: String? = null,
    val sourceSize: Long? = null,
    val sourceModified: Long? = null,
)

private val checkpointJson = Json { ignoreUnknownKeys = true }

internal fun parseLocalCheckpoint(text: String): LocalCheckpoint? = try {
    val json = checkpointJson.decodeFromString<LocalCheckpointJson>(text)
    val chunks = json.chunks
    val transcript = json.text
    if (chunks == null || chunks < 0 || transcript == null) {
        null
    } else {
        LocalCheckpoint(
            chunks = chunks,
            text = transcript,
            modelKey = json.modelKey,
            sourceUri = json.sourceUri,
            sourceSize = json.sourceSize,
            sourceModified = json.sourceModified,
        )
    }
} catch (_: Exception) {
    null
}

internal fun readLocalCheckpointChunks(context: Context, jobId: Int): Int? {
    val file = File(transcriptionCheckpointDir(context), "$jobId.json")
    return try {
        parseLocalCheckpoint(file.readText(Charsets.UTF_8))?.chunks?.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }
}

@Serializable
internal enum class TaskKind {
    LOCAL,
    WEBDAV,
}

@Serializable
internal enum class TaskStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

@Serializable
internal enum class TaskStage {
    QUEUED,
    WAITING_TRANSCRIPTION,
    WAITING_UPLOAD,
    PREPARING,
    DECODING_AUDIO,
    LOADING_MODEL,
    TRANSCRIBING,
    WRITING_TRANSCRIPT,
    UPLOADING,
    DONE,
}

@Serializable
internal data class TranscriptionTask(
    val id: String,
    val kind: TaskKind,
    val status: TaskStatus,
    val stage: TaskStage? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val label: String? = null,
    val errorCode: String? = null,
    val chunksDone: Int? = null,
    val chunksTotal: Int? = null,
    val chunkIndex: Int? = null,
    val decodedSamples: Long? = null,
    val totalSamples: Long? = null,
    val fileIndex: Int? = null,
    val fileCount: Int? = null,
    val sourceUri: String? = null,
    val sourcePath: String? = null,
    val jobId: Int? = null,
    val manual: Boolean = false,
    val overwrite: Boolean = false,
)

internal val TranscriptionTask.isActive: Boolean
    get() = status == TaskStatus.QUEUED || status == TaskStatus.RUNNING

/** Active transcription work only; WebDAV-only upload phases belong in WebDAV settings. */
internal val TranscriptionTask.isVisibleInActiveScreen: Boolean
    get() = isActive && !(kind == TaskKind.WEBDAV &&
        (stage == TaskStage.WAITING_UPLOAD || stage == TaskStage.UPLOADING))

internal fun retryLocalTask(
    current: TranscriptionTask,
    savedChunks: Int?,
    now: Long,
): TranscriptionTask? = when (current.status) {
    TaskStatus.FAILED -> {
        val done = maxOf(current.chunksDone ?: 0, savedChunks ?: 0)
        current.copy(
            status = TaskStatus.QUEUED,
            stage = TaskStage.QUEUED,
            errorCode = null,
            startedAt = null,
            finishedAt = null,
            chunksDone = done.takeIf { it > 0 } ?: current.chunksDone,
            chunksTotal = current.chunksTotal,
            chunkIndex = null,
            decodedSamples = null,
            totalSamples = current.totalSamples,
            fileIndex = null,
            fileCount = null,
            updatedAt = now,
        )
    }
    TaskStatus.CANCELLED -> current.copy(
        status = TaskStatus.QUEUED,
        stage = TaskStage.QUEUED,
        errorCode = null,
        startedAt = null,
        finishedAt = null,
        chunksDone = null,
        chunksTotal = null,
        chunkIndex = null,
        decodedSamples = null,
        totalSamples = null,
        fileIndex = null,
        fileCount = null,
        updatedAt = now,
    )
    else -> null
}

internal data class TaskItem(
    val task: TranscriptionTask,
    val canCancel: Boolean,
    val canRetry: Boolean,
    val queuePosition: Int? = null,
    val queueTotal: Int? = null,
)

internal fun requeueInterruptedLocalTask(
    task: TranscriptionTask,
    savedChunks: Int?,
    now: Long,
): TranscriptionTask = task.copy(
    status = TaskStatus.QUEUED,
    stage = TaskStage.QUEUED,
    errorCode = null,
    startedAt = null,
    finishedAt = null,
    chunksDone = savedChunks,
    chunkIndex = null,
    decodedSamples = null,
    updatedAt = now,
)

internal fun selectLocalTasksToSchedule(
    tasks: List<TranscriptionTask>,
    pendingLocalJobIds: Set<Int>,
    maxSlots: Int,
    transcriptionEnabled: Boolean,
): List<TranscriptionTask> {
    val freeSlots = (maxSlots - pendingLocalJobIds.size).coerceAtLeast(0)
    if (freeSlots == 0) return emptyList()
    return tasks.asSequence()
        .filter { it.kind == TaskKind.LOCAL && it.status == TaskStatus.QUEUED }
        .filter { it.sourceUri != null }
        .filter { task ->
            val jobId = task.jobId ?: return@filter false
            jobId !in pendingLocalJobIds
        }
        .filter { it.manual || transcriptionEnabled }
        .sortedWith(compareBy(
            { it.createdAt },
            { it.jobId ?: Int.MAX_VALUE },
            { it.id },
        ))
        .take(freeSlots)
        .toList()
}

internal fun shouldCancelOnAutomaticDisable(task: TranscriptionTask): Boolean =
    task.kind == TaskKind.LOCAL && task.isActive && !task.manual

/**
 * Durable, limited task history stored in private, credential-protected storage. Each task is a
 * separate atomic file so the UI process and the transcription process can update it safely while
 * the service keeps running. Task records contain only a display basename and private retry
 * coordinates; full paths are never logged or shown in the UI.
 */
internal class TranscriptionTaskStore(context: Context) {
    private val directory = File(context.applicationContext.noBackupFilesDir, "transcription-tasks")
    private val lockFile = File(directory, ".lock")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun list(): List<TranscriptionTask> {
        val files = try {
            directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        } catch (_: Exception) {
            return emptyList()
        }
        val result = ArrayList<TranscriptionTask>(files.size)
        for (file in files) {
            result.add(read(file) ?: continue)
        }
        return result
    }

    fun get(id: String): TranscriptionTask? = read(fileFor(id))

    fun modify(
        id: String,
        default: () -> TranscriptionTask,
        transform: (TranscriptionTask) -> TranscriptionTask,
    ): TranscriptionTask? = try {
        synchronized(processLock) {
            ensureDirectory()
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                    val file = fileFor(id)
                    val existing = read(file)
                    val old = existing ?: default()
                    val updated = transform(old)
                    if (existing == null || updated != existing) {
                        write(file, updated)
                        prune()
                    }
                    updated
                } finally {
                    lock.release()
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not update transcription task (${e.javaClass.simpleName})")
        null
    }

    fun putIfAbsent(id: String, create: () -> TranscriptionTask): TranscriptionTask? = try {
        synchronized(processLock) {
            ensureDirectory()
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                    val file = fileFor(id)
                    val existing = read(file)
                    if (existing != null) {
                        existing
                    } else {
                        val created = create()
                        write(file, created)
                        prune()
                        created
                    }
                } finally {
                    lock.release()
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not create transcription task (${e.javaClass.simpleName})")
        null
    }

    fun modifyExisting(
        id: String,
        transform: (TranscriptionTask) -> TranscriptionTask,
    ): TranscriptionTask? = try {
        synchronized(processLock) {
            ensureDirectory()
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                    val file = fileFor(id)
                    val existing = read(file)
                    if (existing == null) {
                        null
                    } else {
                        val updated = transform(existing)
                        if (updated != existing) {
                            write(file, updated)
                            prune()
                        }
                        updated
                    }
                } finally {
                    lock.release()
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not update transcription task (${e.javaClass.simpleName})")
        null
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create transcription task directory")
        }
    }

    private fun fileFor(id: String): File {
        val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(directory, "$safe.json")
    }

    private fun read(file: File): TranscriptionTask? {
        val text = try {
            // Writers atomically replace the base file. AtomicFile.openRead may remove
            // a .new file while another process is still writing it.
            file.readText(Charsets.UTF_8)
        } catch (_: FileNotFoundException) {
            return null
        } catch (_: Exception) {
            return null
        }
        return try {
            json.decodeFromString<TranscriptionTask>(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun write(file: File, task: TranscriptionTask) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(json.encodeToString(task).encodeToByteArray())
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < PRUNE_INTERVAL_MS) return
        lastPruneAt = now
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?: return
        if (files.size <= MAX_TERMINAL_TASKS) return
        val records = files.mapNotNull { file -> read(file)?.let { file to it } }
        val terminal = records
            .filter { !it.second.isActive }
            .sortedByDescending { it.second.finishedAt ?: it.second.updatedAt }
        if (terminal.size <= MAX_TERMINAL_TASKS) return
        for ((file, _) in terminal.drop(MAX_TERMINAL_TASKS)) {
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "TranscriptionTasks"
        private const val MAX_TERMINAL_TASKS = 100
        private const val PRUNE_INTERVAL_MS = 30_000L
        private val processLock = Any()
        private var lastPruneAt = 0L
    }
}

internal object TranscriptionTasks {
    private const val TAG = "TranscriptionTasks"
    private const val STALE_GRACE_MS = 5_000L

    fun get(context: Context, id: String): TranscriptionTask? =
        TranscriptionTaskStore(context).get(id)

    fun modify(
        context: Context,
        id: String,
        kind: TaskKind,
        defaultLabel: String? = null,
        defaultJobId: Int? = null,
        defaultSourceUri: String? = null,
        defaultSourcePath: String? = null,
        defaultManual: Boolean = false,
        defaultOverwrite: Boolean = false,
        skipIfCancelled: Boolean = false,
        transform: (TranscriptionTask) -> TranscriptionTask,
    ): TranscriptionTask? {
        val now = System.currentTimeMillis()
        return TranscriptionTaskStore(context).modify(
            id,
            default = {
                TranscriptionTask(
                    id = id,
                    kind = kind,
                    status = TaskStatus.QUEUED,
                    stage = if (kind == TaskKind.WEBDAV) {
                        TaskStage.WAITING_TRANSCRIPTION
                    } else {
                        TaskStage.QUEUED
                    },
                    createdAt = now,
                    updatedAt = now,
                    label = defaultLabel,
                    sourceUri = defaultSourceUri,
                    sourcePath = defaultSourcePath,
                    jobId = defaultJobId,
                    manual = defaultManual,
                    overwrite = defaultOverwrite,
                )
            },
            transform = { current ->
                if (skipIfCancelled && current.status == TaskStatus.CANCELLED) {
                    current
                } else {
                    transform(current)
                }
            },
        )
    }

    fun modifyExisting(
        context: Context,
        id: String,
        skipIfCancelled: Boolean = false,
        transform: (TranscriptionTask) -> TranscriptionTask,
    ): TranscriptionTask? = TranscriptionTaskStore(context).modifyExisting(id) { current ->
        if (skipIfCancelled && current.status == TaskStatus.CANCELLED) {
            current
        } else {
            transform(current)
        }
    }

    fun list(context: Context): List<TaskItem> = synchronized(reconcileLock) {
        val items = reconcile(context)
        runCatching {
            TranscriptionJobService.scheduleLocalQueue(context.applicationContext)
        }
        items
    }

    private val reconcileLock = Any()

    private data class PendingLocalSource(
        val uri: String,
        val path: String?,
        val manual: Boolean,
        val overwrite: Boolean,
    )

    private fun reconcile(context: Context): List<TaskItem> {
        val app = context.applicationContext
        val store = TranscriptionTaskStore(app)
        val tasks = store.list().associateBy { it.id }.toMutableMap()
        val now = System.currentTimeMillis()
        val prefs = Preferences(app)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        val component = ComponentName(app, TranscriptionJobService::class.java)
        val pendingLocal = try {
            scheduler.allPendingJobs.mapNotNull { job ->
                if (job.service != component) return@mapNotNull null
                val uri = job.extras.getString(TRANSCRIPTION_URI_EXTRA) ?: return@mapNotNull null
                val path = job.extras.getString(TRANSCRIPTION_PATH_EXTRA)
                val manual = job.extras.getBoolean(TRANSCRIPTION_MANUAL_EXTRA, false)
                val overwrite = job.extras.getBoolean(TRANSCRIPTION_OVERWRITE_EXTRA, false)
                job.id to PendingLocalSource(uri, path, manual, overwrite)
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val transcriptionAlive = transcriptionProcessAlive(app)

        // Adopt jobs scheduled by older builds that do not have a task record yet.
        for ((jobId, source) in pendingLocal) {
            val id = localTaskId(jobId)
            val existing = tasks[id]
            val label = labelForRecording(source.path, source.uri)
            if (existing == null) {
                val chunks = readLocalCheckpointChunks(app, jobId)
                val created = store.putIfAbsent(id) {
                    TranscriptionTask(
                        id = id,
                        kind = TaskKind.LOCAL,
                        status = TaskStatus.QUEUED,
                        stage = TaskStage.QUEUED,
                        createdAt = now,
                        updatedAt = now,
                        label = label,
                        chunksDone = chunks,
                        sourceUri = source.uri,
                        sourcePath = source.path,
                        jobId = jobId,
                        manual = source.manual,
                        overwrite = source.overwrite,
                    )
                }
                if (created != null) tasks[id] = created
            } else if (existing.kind == TaskKind.LOCAL && existing.isActive) {
                var updated = existing
                if (updated.label == null) updated = updated.copy(label = label)
                if (updated.sourceUri == null) {
                    updated = updated.copy(sourceUri = source.uri, sourcePath = source.path)
                }
                if (updated.jobId == null) updated = updated.copy(jobId = jobId)
                if (!updated.manual && source.manual) updated = updated.copy(manual = true)
                if (!updated.overwrite && source.overwrite) updated = updated.copy(overwrite = true)
                if (updated.chunksDone == null && updated.status == TaskStatus.QUEUED) {
                    updated = updated.copy(chunksDone = readLocalCheckpointChunks(app, jobId))
                }
                if (updated != existing) {
                    val modified = store.modify(id, { updated }) { current ->
                        if (current == existing) updated else current
                    }
                    if (modified != null) tasks[id] = modified
                }
            }
        }

        for (task in tasks.values.toList()) {
            if (task.kind != TaskKind.LOCAL) continue
            val jobId = task.jobId ?: task.id.removePrefix("local:").toIntOrNull() ?: continue
            val hasPending = pendingLocal.containsKey(jobId)
            if (task.status == TaskStatus.CANCELLED) {
                if (hasPending) runCatching { scheduler.cancel(jobId) }
                continue
            }
            if (!task.isActive) continue
            val notAlive = transcriptionAlive == false
            val stale = now - task.updatedAt > STALE_GRACE_MS
            when {
                task.status == TaskStatus.RUNNING && notAlive && stale -> {
                    val chunks = readLocalCheckpointChunks(app, jobId)
                    val next = if (task.sourceUri != null) {
                        requeueInterruptedLocalTask(task, chunks, now)
                    } else {
                        task.copy(
                            status = TaskStatus.FAILED,
                            stage = null,
                            errorCode = "interrupted",
                            chunksDone = chunks,
                            chunkIndex = null,
                            decodedSamples = null,
                            finishedAt = now,
                            updatedAt = now,
                        )
                    }
                    val modified = store.modify(task.id, { next }) { current ->
                        if (current == task) next else current
                    }
                    if (modified != null) tasks[task.id] = modified
                }
            }
        }

        val queue = WebDavQueue(app)
        val unlocked = try {
            app.getSystemService(UserManager::class.java).isUserUnlocked
        } catch (_: Exception) {
            false
        }
        var snapshotsLoaded = false
        val snapshots = if (unlocked) {
            try {
                val loaded = queue.taskSnapshots()
                snapshotsLoaded = true
                loaded
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val snapshotIds = snapshots.mapTo(mutableSetOf()) { it.id }
        val retryableWebDav = mutableMapOf<String, Boolean>()

        for (snapshot in snapshots) {
            val id = webDavTaskId(snapshot.id)
            val existing = tasks[id]
            val label = snapshot.label ?: existing?.label
            val derived = when {
                snapshot.error != null -> {
                    val chunks = existing?.chunksDone ?: if (snapshot.checkpointPresent) {
                        queue.readTranscriptionCheckpointChunks(snapshot.id)
                    } else {
                        null
                    }
                    val sameFailure = existing != null &&
                        existing.status == TaskStatus.FAILED &&
                        existing.errorCode == snapshot.error &&
                        existing.label == label &&
                        existing.chunksDone == chunks
                    if (sameFailure) {
                        existing
                    } else {
                        TranscriptionTask(
                            id = id,
                            kind = TaskKind.WEBDAV,
                            status = TaskStatus.FAILED,
                            stage = null,
                            createdAt = existing?.createdAt ?: now,
                            updatedAt = now,
                            finishedAt = existing?.finishedAt ?: now,
                            label = label,
                            errorCode = snapshot.error,
                            chunksDone = chunks,
                            chunksTotal = existing?.chunksTotal,
                        )
                    }
                }
                snapshot.transcriptionRequired -> {
                    val running = existing != null && existing.status == TaskStatus.RUNNING &&
                        (transcriptionAlive != false || now - existing.updatedAt <= STALE_GRACE_MS)
                    if (running) {
                        existing.copy(label = label)
                    } else {
                        val chunks = existing?.chunksDone ?: if (snapshot.checkpointPresent) {
                            queue.readTranscriptionCheckpointChunks(snapshot.id)
                        } else {
                            null
                        }
                        val queued = existing != null &&
                            existing.status == TaskStatus.QUEUED &&
                            existing.stage == TaskStage.WAITING_TRANSCRIPTION &&
                            existing.errorCode == null &&
                            existing.finishedAt == null &&
                            existing.label == label &&
                            existing.chunksDone == chunks &&
                            existing.fileIndex == null &&
                            existing.fileCount == null
                        if (queued) {
                            existing
                        } else {
                            TranscriptionTask(
                                id = id,
                                kind = TaskKind.WEBDAV,
                                status = TaskStatus.QUEUED,
                                stage = TaskStage.WAITING_TRANSCRIPTION,
                                createdAt = existing?.createdAt ?: now,
                                updatedAt = now,
                                label = label,
                                chunksDone = chunks,
                                chunksTotal = existing?.chunksTotal,
                            )
                        }
                    }
                }
                else -> {
                    val running = existing != null && existing.status == TaskStatus.RUNNING
                    if (snapshot.uploadActive && running) {
                        existing.copy(label = label)
                    } else {
                        val queued = existing != null &&
                            existing.status == TaskStatus.QUEUED &&
                            existing.stage == TaskStage.WAITING_UPLOAD &&
                            existing.errorCode == null &&
                            existing.finishedAt == null &&
                            existing.label == label &&
                            existing.fileIndex == null &&
                            existing.fileCount == null &&
                            existing.decodedSamples == null &&
                            existing.chunkIndex == null
                        if (queued) {
                            existing
                        } else {
                            TranscriptionTask(
                                id = id,
                                kind = TaskKind.WEBDAV,
                                status = TaskStatus.QUEUED,
                                stage = TaskStage.WAITING_UPLOAD,
                                createdAt = existing?.createdAt ?: now,
                                updatedAt = now,
                                label = label,
                            )
                        }
                    }
                }
            }.let {
                it.copy(
                    sourceUri = snapshot.sourceUri ?: existing?.sourceUri,
                    sourcePath = snapshot.sourcePath ?: existing?.sourcePath,
                )
            }
            retryableWebDav[id] = snapshot.retryable
            if (existing == null) {
                val created = store.putIfAbsent(id) { derived }
                if (created != null) tasks[id] = created
            } else if (derived != existing) {
                val modified = store.modify(id, { derived }) { current ->
                    if (current == existing) derived else current
                }
                if (modified != null) tasks[id] = modified
            }
        }

        if (snapshotsLoaded) {
            for (task in tasks.values.toList()) {
                if (task.kind != TaskKind.WEBDAV || !task.isActive) continue
                val entryId = task.id.removePrefix("webdav:")
                if (entryId in snapshotIds || now - task.updatedAt <= STALE_GRACE_MS) continue
                val next = task.copy(
                    status = TaskStatus.FAILED,
                    stage = null,
                    errorCode = "interrupted",
                    finishedAt = now,
                    updatedAt = now,
                    chunkIndex = null,
                    decodedSamples = null,
                    fileIndex = null,
                    fileCount = null,
                )
                val modified = store.modify(task.id, { next }) { current ->
                    if (current == task) next else current
                }
                if (modified != null) tasks[task.id] = modified
            }
        }

        val localModelReady = TranscriptionModel.isReady(app)
        val active = tasks.values
            .filter { it.isActive }
            .sortedWith(compareBy(
                { if (it.status == TaskStatus.RUNNING) 0 else 1 },
                { -it.updatedAt },
            ))
        val history = tasks.values
            .filter { !it.isActive }
            .sortedByDescending { it.finishedAt ?: it.updatedAt }
        val queuePositions = computeQueuePositions(
            tasks = tasks.values.toList(),
            webDavOrder = snapshots.map { webDavTaskId(it.id) },
            transcriptionEnabled = prefs.transcriptionEnabled,
        )

        return (active + history).map { task ->
            val canRetry = when (task.kind) {
                TaskKind.LOCAL -> (task.status == TaskStatus.FAILED ||
                    task.status == TaskStatus.CANCELLED) &&
                    task.sourceUri != null && task.sourcePath != null &&
                    localModelReady &&
                    (task.manual || prefs.transcriptionEnabled)
                TaskKind.WEBDAV -> task.status == TaskStatus.FAILED &&
                    retryableWebDav[task.id] == true
            }
            val queuePosition = queuePositions[task.id]
            TaskItem(
                task = task,
                canCancel = task.kind == TaskKind.LOCAL && task.isActive,
                canRetry = canRetry,
                queuePosition = queuePosition?.position,
                queueTotal = queuePosition?.total,
            )
        }
    }

}

internal fun transcriptionProcessAlive(context: Context): Boolean? = try {
    val processName = context.applicationInfo.processName + ":transcription"
    val processes = context.getSystemService(ActivityManager::class.java)
        .runningAppProcesses
    if (processes.isNullOrEmpty()) {
        null
    } else {
        processes.any { it.processName == processName }
    }
} catch (_: Exception) {
    null
}

internal fun labelForRecording(path: String?, uri: String?): String? {
    val fromPath = path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    val fromUri = uri?.let { value ->
        val parsed = runCatching { Uri.parse(value) }.getOrNull()
        parsed?.lastPathSegment?.substringAfterLast('/')?.let { segment ->
            runCatching { Uri.decode(segment) }.getOrNull() ?: segment
        }?.takeIf { it.isNotBlank() }
    }
    return sanitizeTaskLabel(fromPath ?: fromUri)
}

internal fun sanitizeTaskLabel(label: String?): String? =
    label?.trim()?.split('/')?.lastOrNull()?.takeIf { it.isNotBlank() }?.take(120)
