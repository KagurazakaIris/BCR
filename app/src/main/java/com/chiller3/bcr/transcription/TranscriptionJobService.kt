/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import android.os.UserManager
import android.util.AtomicFile
import android.util.Log
import androidx.core.net.toUri
import com.chiller3.bcr.Notifications
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.RecorderProvider
import com.chiller3.bcr.extension.toDocumentFile
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.webdav.WebDavQueue
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class TranscriptionJobService : JobService() {
    data class ManualTranscriptionResult(
        val queued: Int,
        val skipped: Int,
        val failed: Int,
        val unavailable: Boolean,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val stopped = mutableMapOf<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val cancelled = AtomicBoolean()
        stopped[params.jobId] = cancelled
        val webDav = isWebDavJob(params.jobId)
        executor.execute {
            var retry = false
            if (webDav) webDavGate.acquireUninterruptibly()
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val model = TranscriptionModel.selected(this)
                val gate = if (model.engine == TranscriptionEngine.QWEN) qwenGate else tinyAsrGate
                gate.acquireUninterruptibly()
                try {
                    if (!cancelled.get()) {
                        val tinyAsrThreads = if (model.engine == TranscriptionEngine.TINYASR) {
                            TINYASR_THREADS_PER_JOB
                        } else {
                            0
                        }
                        if (webDav) {
                            transcribeWebDav(cancelled::get, model, tinyAsrThreads)
                        } else {
                            transcribe(params, cancelled::get, model, tinyAsrThreads)
                        }
                    }
                } finally {
                    gate.release()
                }
            } catch (_: InterruptedIOException) {
                // The scheduler can stop us between chunks. The checkpoint stays available,
                // except when the task was explicitly cancelled from the task list.
                if (!webDav) {
                    val taskId = localTaskId(params.jobId)
                    if (cancelled.get()) {
                        markLocalQueued(taskId, params.jobId)
                    } else {
                        markLocalFailed(taskId, "interrupted")
                        notifyResult(params.jobId, null)
                    }
                }
            } catch (e: Exception) {
                // Log the type only: MediaExtractor and SAF errors can contain the recording URI.
                Log.w(TAG, "Transcription failed (${e.javaClass.simpleName})")
                if (!cancelled.get()) {
                    if (webDav) {
                        retry = true
                    } else {
                        markLocalFailed(localTaskId(params.jobId), errorCodeFor(e))
                        notifyResult(params.jobId, null)
                    }
                }
            } catch (e: LinkageError) {
                Log.e(TAG, "Could not load the offline transcription engine", e)
                if (!cancelled.get() && !webDav) {
                    markLocalFailed(localTaskId(params.jobId), "engine")
                    notifyResult(params.jobId, null)
                }
            } finally {
                if (webDav) webDavGate.release()
                if (!webDav &&
                    TranscriptionTasks.get(this, localTaskId(params.jobId))?.status == TaskStatus.CANCELLED
                ) {
                    transcriptionCheckpoint(this, params.jobId).delete()
                }
                val app = applicationContext
                handler.post {
                    if (stopped[params.jobId] === cancelled) {
                        stopped.remove(params.jobId)
                        // Checkpoints are cleared only after completion or explicit cancellation.
                        // Failures and scheduler stops keep them so retry/resume can continue.
                        jobFinished(params, retry && params.jobId != WEBDAV_RECOVERY)
                        if (!webDav) {
                            requestLocalQueue(app, delayMillis = 300L)
                        }
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped.remove(params.jobId)?.set(true)
        return true
    }

    override fun onDestroy() {
        stopped.values.forEach { it.set(true) }
        stopped.clear()
        super.onDestroy()
    }

    private fun transcribe(
        params: JobParameters,
        stopped: () -> Boolean,
        model: SelectedTranscriptionModel,
        tinyAsrThreads: Int,
    ) {
        val taskId = localTaskId(params.jobId)
        val existingTask = TranscriptionTasks.get(this, taskId)
        if (existingTask?.status == TaskStatus.CANCELLED) return
        val extras = params.extras
        val uriString = extras.getString(TRANSCRIPTION_URI_EXTRA) ?: existingTask?.sourceUri
        if (uriString == null) {
            markLocalFailed(taskId, "audio_missing")
            notifyResult(params.jobId, null)
            return
        }
        val path = extras.getString(TRANSCRIPTION_PATH_EXTRA) ?: existingTask?.sourcePath ?: ""
        val manual = existingTask?.manual == true ||
            extras.getBoolean(TRANSCRIPTION_MANUAL_EXTRA, false)
        val overwrite = existingTask?.overwrite == true ||
            extras.getBoolean(TRANSCRIPTION_OVERWRITE_EXTRA, false)
        if (!manual && !TranscriptionModel.isTranscriptionEnabled(this)) {
            markCancelledRecord(this, taskId, params.jobId, uriString, path, false)
            transcriptionCheckpoint(this, params.jobId).delete()
            return
        }
        val uri = uriString.toUri()
        markLocalRunning(taskId, params.jobId, uriString, path, manual, overwrite)

        if (!uri.toDocumentFile(this).exists()) {
            markLocalFailed(taskId, "audio_missing")
            notifyResult(params.jobId, null)
            return
        }
        val output = TranscriptionOutput.forRecording(this, uri, path)
            ?: throw IllegalStateException("Could not locate the recording's output folder")
        if (output.existing() != null && !overwrite) {
            markLocalCompleted(taskId)
            transcriptionCheckpoint(this, params.jobId).delete()
            return
        }

        val directory = TranscriptionModel.installedDirectory(this, model)
            ?: throw FileNotFoundException("Offline transcription model is missing")
        val text = transcribeRecording(
            uri = uri,
            directory = directory,
            model = model,
            checkpoint = transcriptionCheckpoint(this, params.jobId),
            taskId = taskId,
            stopped = stopped,
            tinyAsrThreads = tinyAsrThreads,
            overwrite = overwrite,
        )
        updateTask(taskId) {
            it.copy(
                status = TaskStatus.RUNNING,
                stage = TaskStage.WRITING_TRANSCRIPT,
                chunkIndex = null,
                errorCode = null,
                updatedAt = System.currentTimeMillis(),
            )
        }
        val result = output.write(this, text, stopped, overwrite)
        if (stopped()) throw InterruptedIOException()
        if (result == null && (overwrite || output.existing() == null)) {
            throw IOException("Could not publish the transcript")
        }
        markLocalCompleted(taskId)
        transcriptionCheckpoint(this, params.jobId).delete()
        if (result != null) {
            notifyResult(params.jobId, result.uri)
        }
    }

    private fun loadLocalCheckpoint(
        checkpoint: AtomicFile,
        expectedModelKey: String,
        sourceUri: String,
        sourceSize: Long?,
        sourceModified: Long?,
    ): LocalCheckpoint {
        val raw = try {
            checkpoint.readFully().toString(Charsets.UTF_8)
        } catch (_: FileNotFoundException) {
            return LocalCheckpoint(0, "", expectedModelKey, sourceUri, sourceSize, sourceModified)
        }
        val parsed = parseLocalCheckpoint(raw)
        if (parsed != null) {
            val legacyQwenAuto = "qwen:${QwenAsr.MODEL_REVISION}:auto"
            val modelMatches = when {
                parsed.modelKey == expectedModelKey -> true
                parsed.modelKey == null -> expectedModelKey == legacyQwenAuto
                else -> false
            }
            val sourceMatches =
                (parsed.sourceUri == null || parsed.sourceUri == sourceUri) &&
                    (parsed.sourceSize == null || sourceSize == null || parsed.sourceSize == sourceSize) &&
                    (parsed.sourceModified == null || sourceModified == null ||
                        parsed.sourceModified == sourceModified)
            if (modelMatches && sourceMatches) {
                return parsed.copy(
                    modelKey = expectedModelKey,
                    sourceUri = parsed.sourceUri ?: sourceUri,
                    sourceSize = parsed.sourceSize ?: sourceSize,
                    sourceModified = parsed.sourceModified ?: sourceModified,
                )
            }
            Log.i(TAG, "Discarding transcription checkpoint for a different model or recording")
            runCatching { checkpoint.delete() }
            return LocalCheckpoint(0, "", expectedModelKey, sourceUri, sourceSize, sourceModified)
        }
        Log.w(TAG, "Discarding corrupt transcription checkpoint")
        runCatching { checkpoint.delete() }
        return LocalCheckpoint(0, "", expectedModelKey, sourceUri, sourceSize, sourceModified)
    }

    private fun transcribeWebDav(
        stopped: () -> Boolean,
        model: SelectedTranscriptionModel,
        tinyAsrThreads: Int,
    ) {
        if (!TranscriptionModel.isTranscriptionEnabled(this)) return
        val queue = WebDavQueue(this)
        if (!queue.hasPendingTranscription()) return
        // Installation or selecting an installed model schedules the queue again.
        val directory = TranscriptionModel.installedDirectory(this, model) ?: return
        queue.prepareTranscripts(
            stopped = { stopped() || !TranscriptionModel.isTranscriptionEnabled(this) },
            transcribe = { taskId, uri, checkpoint, checkStopped ->
                transcribeRecording(
                    uri = uri,
                    directory = directory,
                    model = model,
                    checkpoint = checkpoint,
                    taskId = taskId,
                    stopped = checkStopped,
                    tinyAsrThreads = tinyAsrThreads,
                )
            },
        )
    }

    private fun transcribeRecording(
        uri: Uri,
        directory: File,
        model: SelectedTranscriptionModel,
        checkpoint: AtomicFile,
        taskId: String,
        stopped: () -> Boolean,
        tinyAsrThreads: Int = 0,
        overwrite: Boolean = false,
    ): String {
        val modelKey = model.checkpointKey
        val sourceUri = uri.toString()
        val sourceDocument = uri.toDocumentFile(this)
        val sourceSize = sourceDocument.length().takeIf { it > 0L }
        val sourceModified = sourceDocument.lastModified().takeIf { it > 0L }
        val progress = loadLocalCheckpoint(
            checkpoint,
            modelKey,
            sourceUri,
            sourceSize,
            sourceModified,
        )
        val completed = progress.chunks
        val savedChunks = completed.takeIf { it > 0 }
        updateTask(taskId) { current ->
            if (current.chunksDone == savedChunks) {
                current
            } else {
                current.copy(
                    chunksDone = savedChunks,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        val transcript = StringBuilder(progress.text)
        var chunks = 0
        var recognizer: TranscriptionRecognizer? = null
        var totalChunks: Int? = null
        var lastDecodeUpdate = 0L
        try {
            RecordingPcm.read(
                context = this,
                uri = uri,
                cancelled = stopped,
                onProgress = { decoded, total ->
                    val knownChunks = RecordingPcm.chunkCount(total)
                    if (knownChunks != null) {
                        totalChunks = knownChunks
                    }
                    val now = System.currentTimeMillis()
                    val isFinal = total != null && total > 0L && decoded >= total
                    if (lastDecodeUpdate == 0L || isFinal ||
                        now - lastDecodeUpdate >= PROGRESS_UPDATE_INTERVAL_MS
                    ) {
                        lastDecodeUpdate = now
                        updateTask(taskId) { current ->
                            val nextTotalSamples = total ?: current.totalSamples
                            val nextChunksTotal = knownChunks ?: current.chunksTotal
                            val nextDecoded = maxOf(current.decodedSamples ?: 0L, decoded)
                                .let { value ->
                                    if (nextTotalSamples != null && nextTotalSamples > 0L) {
                                        value.coerceIn(0L, nextTotalSamples)
                                    } else {
                                        value.coerceAtLeast(0L)
                                    }
                                }
                            if (current.status == TaskStatus.RUNNING &&
                                current.stage == TaskStage.DECODING_AUDIO &&
                                current.errorCode == null &&
                                current.chunkIndex == null &&
                                current.decodedSamples == nextDecoded &&
                                current.totalSamples == nextTotalSamples &&
                                current.chunksTotal == nextChunksTotal
                            ) {
                                current
                            } else {
                                current.copy(
                                    status = TaskStatus.RUNNING,
                                    stage = TaskStage.DECODING_AUDIO,
                                    errorCode = null,
                                    decodedSamples = nextDecoded,
                                    totalSamples = nextTotalSamples,
                                    chunksTotal = nextChunksTotal,
                                    chunkIndex = null,
                                    updatedAt = now,
                                )
                            }
                        }
                    }
                },
            ) { samples ->
                chunks++
                if (chunks > completed) {
                    if (samples.any { abs(it) > 0.001f }) {
                        val engine = recognizer ?: run {
                            val now = System.currentTimeMillis()
                            updateTask(taskId) {
                                it.copy(
                                    status = TaskStatus.RUNNING,
                                    stage = TaskStage.LOADING_MODEL,
                                    errorCode = null,
                                    chunkIndex = null,
                                    updatedAt = now,
                                )
                            }
                            TranscriptionModel.createRecognizer(model, directory, tinyAsrThreads)
                                .also { recognizer = it }
                        }
                        val now = System.currentTimeMillis()
                        updateTask(taskId) {
                            it.copy(
                                status = TaskStatus.RUNNING,
                                stage = TaskStage.TRANSCRIBING,
                                errorCode = null,
                                chunkIndex = chunks,
                                chunksDone = maxOf(0, chunks - 1),
                                chunksTotal = totalChunks ?: it.chunksTotal,
                                updatedAt = now,
                            )
                        }
                        val text = engine.transcribe(samples).trim()
                        if (stopped()) throw InterruptedIOException()
                        if (text.isNotEmpty()) {
                            transcript.appendLine(text)
                        }
                    }
                    if (stopped()) throw InterruptedIOException()
                    val state = JSONObject()
                        .put("chunks", chunks)
                        .put("text", transcript.toString())
                        .put("modelKey", modelKey)
                        .put("sourceUri", sourceUri)
                    if (sourceSize != null) state.put("sourceSize", sourceSize)
                    if (sourceModified != null) state.put("sourceModified", sourceModified)
                    val stream = checkpoint.startWrite()
                    try {
                        stream.write(state.toString().toByteArray(Charsets.UTF_8))
                        checkpoint.finishWrite(stream)
                    } catch (e: Exception) {
                        checkpoint.failWrite(stream)
                        throw e
                    }
                    val now = System.currentTimeMillis()
                    updateTask(taskId) {
                        it.copy(
                            status = TaskStatus.RUNNING,
                            stage = TaskStage.DECODING_AUDIO,
                            errorCode = null,
                            chunksDone = chunks,
                            chunksTotal = totalChunks ?: it.chunksTotal,
                            chunkIndex = null,
                            updatedAt = now,
                        )
                    }
                }
            }
        } finally {
            recognizer?.close()
        }
        return transcript.toString()
    }

    private fun updateTask(taskId: String, transform: (TranscriptionTask) -> TranscriptionTask): TranscriptionTask? =
        TranscriptionTasks.modifyExisting(this, taskId, skipIfCancelled = true) { current ->
            if (current.status == TaskStatus.CANCELLED) current else transform(current)
        }

    private fun markLocalRunning(
        taskId: String,
        jobId: Int,
        uri: String,
        path: String,
        manual: Boolean,
        overwrite: Boolean,
    ) {
        val label = labelForRecording(path, uri)
        val now = System.currentTimeMillis()
        TranscriptionTasks.modify(
            this,
            taskId,
            TaskKind.LOCAL,
            defaultLabel = label,
            defaultJobId = jobId,
            defaultSourceUri = uri,
            defaultSourcePath = path,
            defaultManual = manual,
            defaultOverwrite = overwrite,
        ) { current ->
            if (current.status == TaskStatus.CANCELLED) {
                current
            } else {
                current.copy(
                    status = TaskStatus.RUNNING,
                    stage = TaskStage.PREPARING,
                    errorCode = null,
                    startedAt = current.startedAt ?: now,
                    finishedAt = null,
                    updatedAt = now,
                    label = current.label ?: label,
                    sourceUri = current.sourceUri ?: uri,
                    sourcePath = current.sourcePath ?: path,
                    jobId = current.jobId ?: jobId,
                    manual = current.manual || manual,
                    overwrite = current.overwrite || overwrite,
                    chunkIndex = null,
                    decodedSamples = null,
                    fileIndex = null,
                    fileCount = null,
                )
            }
        }
    }

    private fun markLocalCompleted(taskId: String) {
        val now = System.currentTimeMillis()
        TranscriptionTasks.modifyExisting(this, taskId, skipIfCancelled = true) { current ->
            if (current.status == TaskStatus.CANCELLED || current.status == TaskStatus.COMPLETED) {
                current
            } else {
                current.copy(
                    status = TaskStatus.COMPLETED,
                    stage = TaskStage.DONE,
                    errorCode = null,
                    finishedAt = now,
                    updatedAt = now,
                    chunkIndex = null,
                    decodedSamples = null,
                    fileIndex = null,
                    fileCount = null,
                )
            }
        }
    }

    private fun markLocalFailed(taskId: String, errorCode: String) {
        val now = System.currentTimeMillis()
        TranscriptionTasks.modifyExisting(this, taskId, skipIfCancelled = true) { current ->
            if (current.status == TaskStatus.CANCELLED || current.status == TaskStatus.COMPLETED) {
                current
            } else {
                current.copy(
                    status = TaskStatus.FAILED,
                    stage = null,
                    errorCode = errorCode,
                    finishedAt = now,
                    updatedAt = now,
                    chunkIndex = null,
                    decodedSamples = null,
                    fileIndex = null,
                    fileCount = null,
                )
            }
        }
    }

    private fun markLocalQueued(taskId: String, jobId: Int) {
        val now = System.currentTimeMillis()
        val chunks = readLocalCheckpointChunks(this, jobId)
        TranscriptionTasks.modifyExisting(this, taskId, skipIfCancelled = true) { current ->
            if (current.status != TaskStatus.RUNNING) {
                current
            } else {
                current.copy(
                    status = TaskStatus.QUEUED,
                    stage = TaskStage.QUEUED,
                    errorCode = null,
                    finishedAt = null,
                    startedAt = null,
                    chunksDone = chunks ?: current.chunksDone,
                    chunkIndex = null,
                    decodedSamples = null,
                    updatedAt = now,
                )
            }
        }
    }

    private fun errorCodeFor(e: Exception): String = when {
        e.message == "Offline transcription model is missing" -> "model_missing"
        e is IOException && e.message?.let { message ->
            message.contains("Qwen3-ASR model files are missing") ||
                message.contains("Failed to load Qwen3-ASR model") ||
                message.contains("TinyASR model files are missing") ||
                message.contains("Failed to load TinyASR model")
        } == true -> "model_missing"
        e is IOException && e.message?.let { message ->
            message.startsWith("Qwen3-ASR") || message.startsWith("TinyASR")
        } == true -> "engine"
        e is FileNotFoundException -> "audio_missing"
        e is SecurityException -> "permission"
        e is IOException -> "audio"
        e is IllegalStateException &&
            e.message == "Could not locate the recording's output folder" -> "output"
        else -> "unknown"
    }

    private fun notifyResult(id: Int, result: Uri?) {
        val channel = if (result == null) Notifications.CHANNEL_ID_FAILURE else Notifications.CHANNEL_ID_SUCCESS
        val notification = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_launcher_quick_settings)
            .setContentTitle(getString(if (result == null) R.string.transcription_failed else R.string.transcription_saved))
            .setAutoCancel(true)
        if (result != null) {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(RecorderProvider.fromOrigUri(result), TranscriptionOutput.MIME_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            notification.setContentIntent(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        }
        getSystemService(NotificationManager::class.java).notify(TAG, id, notification.build())
    }

    companion object {
        private const val TAG = "TranscriptionJob"
        internal const val MAX_PARALLEL_LOCAL_TRANSCRIPTIONS = 3
        private const val TINYASR_THREADS_PER_JOB = 2
        private const val WEBDAV_IMMEDIATE = -1
        private const val WEBDAV_RECOVERY = -2
        private const val PROGRESS_UPDATE_INTERVAL_MS = 1_000L
        // TinyASR models are small enough to run a few jobs in parallel. Qwen contexts are large
        // and share process-wide kernel buffers, so only one Qwen job may run at a time. WebDAV
        // queue processing is serialized so two scheduled WebDAV jobs cannot claim the same entry.
        private val executor = Executors.newFixedThreadPool(MAX_PARALLEL_LOCAL_TRANSCRIPTIONS)
        private val qwenGate = Semaphore(1, true)
        private val tinyAsrGate = Semaphore(MAX_PARALLEL_LOCAL_TRANSCRIPTIONS, true)
        private val webDavGate = Semaphore(1, true)
        private val queueExecutor = Executors.newSingleThreadScheduledExecutor()

        private fun isWebDavJob(id: Int) = id == WEBDAV_IMMEDIATE || id == WEBDAV_RECOVERY

        @Synchronized
        internal fun scheduleWebDav(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, TranscriptionJobService::class.java)
            fun schedule(id: Int, interval: Long? = null) {
                if (scheduler.getPendingJob(id) != null) return
                val job = JobInfo.Builder(id, component)
                    .setPersisted(true)
                    .setRequiresBatteryNotLow(true)
                if (interval != null) job.setPeriodic(interval)
                if (scheduler.schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "Could not schedule WebDAV transcription")
                }
            }

            // Also covers entries committed just as the immediate job finishes.
            schedule(WEBDAV_RECOVERY, 30 * 60 * 1000L)
            schedule(WEBDAV_IMMEDIATE)
        }

        internal fun hasPending(context: Context, recording: Uri): Boolean {
            val value = recording.toString()
            try {
                val scheduler = context.getSystemService(JobScheduler::class.java)
                val component = ComponentName(context, TranscriptionJobService::class.java)
                if (scheduler.allPendingJobs.any { job ->
                        job.service == component &&
                            job.extras.getString(TRANSCRIPTION_URI_EXTRA) == value
                    }
                ) {
                    return true
                }
            } catch (_: Exception) {
            }
            return try {
                value in WebDavQueue(context).pendingLocalTranscriptionUris() ||
                    TranscriptionTaskStore(context).list().any { task ->
                        task.isVisibleInActiveScreen && task.sourceUri == value
                    }
            } catch (_: Exception) {
                false
            }
        }

        private fun markCancelledRecord(
            context: Context,
            taskId: String,
            jobId: Int,
            uri: String?,
            path: String?,
            manual: Boolean = false,
        ) {
            val label = labelForRecording(path, uri)
            val now = System.currentTimeMillis()
            TranscriptionTasks.modify(
                context,
                taskId,
                TaskKind.LOCAL,
                defaultLabel = label,
                defaultJobId = jobId,
                defaultSourceUri = uri,
                defaultSourcePath = path,
                defaultManual = manual,
            ) { current ->
                if (!current.isActive) {
                    current
                } else {
                    current.copy(
                        status = TaskStatus.CANCELLED,
                        stage = null,
                        errorCode = null,
                        finishedAt = now,
                        updatedAt = now,
                        manual = current.manual || manual,
                        chunksDone = null,
                        chunksTotal = null,
                        chunkIndex = null,
                        decodedSamples = null,
                        totalSamples = null,
                        fileIndex = null,
                        fileCount = null,
                    )
                }
            }
        }

        private fun isUnlocked(context: Context): Boolean = try {
            context.getSystemService(UserManager::class.java).isUserUnlocked
        } catch (_: Exception) {
            false
        }

        private fun transcriptExists(context: Context, file: OutputFile): Boolean = try {
            TranscriptionOutput.forRecording(context, file.uri, file.path)?.existing() != null
        } catch (_: Exception) {
            false
        }

        private fun allocateLocalJobId(
            context: Context,
            prefs: Preferences,
            occupied: Set<Int>? = null,
        ): Int {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            repeat(1000) {
                val id = prefs.nextNotificationId
                val free = if (occupied != null) {
                    id !in occupied
                } else {
                    TranscriptionTasks.get(context, localTaskId(id)) == null &&
                        scheduler.getPendingJob(id) == null
                }
                if (id >= 0 && free) {
                    return id
                }
            }
            return prefs.nextNotificationId
        }

        private fun markFailedScheduling(context: Context, taskId: String) {
            val now = System.currentTimeMillis()
            TranscriptionTasks.modifyExisting(context, taskId, skipIfCancelled = true) { current ->
                if (!current.isActive) {
                    current
                } else {
                    current.copy(
                        status = TaskStatus.FAILED,
                        stage = null,
                        errorCode = "scheduling",
                        finishedAt = now,
                        updatedAt = now,
                        chunkIndex = null,
                        decodedSamples = null,
                        fileIndex = null,
                        fileCount = null,
                    )
                }
            }
        }

        private fun notifyFailure(context: Context, id: Int) {
            try {
                val notification = Notification.Builder(context, Notifications.CHANNEL_ID_FAILURE)
                    .setSmallIcon(R.drawable.ic_launcher_quick_settings)
                    .setContentTitle(context.getString(R.string.transcription_failed))
                    .setAutoCancel(true)
                    .build()
                context.getSystemService(NotificationManager::class.java).notify(TAG, id, notification)
            } catch (_: Exception) {
            }
        }

        @Synchronized
        fun enqueue(context: Context, file: OutputFile) {
            val app = context.applicationContext
            val prefs = Preferences(app)
            if (!TranscriptionModel.isTranscriptionEnabled(app) || !isUnlocked(app)) return
            if (prefs.isDeviceProtectedRecording(file.uri)) return

            try {
                TranscriptionModel.refresh(app)
                if (!TranscriptionModel.isReady(app)) return

                val uriString = file.uri.toString()
                if (hasPending(app, file.uri)) return
                if (transcriptExists(app, file)) return
                val jobId = allocateLocalJobId(app, prefs)
                val taskId = localTaskId(jobId)
                val label = labelForRecording(file.path, uriString)
                val created = TranscriptionTasks.modify(
                    app,
                    taskId,
                    TaskKind.LOCAL,
                    defaultLabel = label,
                    defaultJobId = jobId,
                    defaultSourceUri = uriString,
                    defaultSourcePath = file.path,
                    defaultManual = false,
                ) { it }
                if (created == null || created.sourceUri != uriString) return
                requestLocalQueue(app)
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule transcription (${e.javaClass.simpleName})")
            }
        }

        @Synchronized
        fun enqueueManual(
            context: Context,
            files: List<OutputFile>,
            overwriteExisting: Boolean = false,
        ): ManualTranscriptionResult {
            val app = context.applicationContext
            if (files.isEmpty()) {
                return ManualTranscriptionResult(0, 0, 0, false)
            }
            val modelReady = try {
                TranscriptionModel.refresh(app)
                TranscriptionModel.isReady(app)
            } catch (e: Exception) {
                Log.w(TAG, "Could not check transcription model (${e.javaClass.simpleName})")
                false
            }
            if (!isUnlocked(app) || !modelReady) {
                return ManualTranscriptionResult(0, 0, 0, true)
            }

            var skipped = 0
            var failed = 0
            val createdIds = ArrayList<String>(files.size)
            try {
                val prefs = Preferences(app)
                val store = TranscriptionTaskStore(app)
                val tasks = store.list()
                val scheduler = app.getSystemService(JobScheduler::class.java)
                val component = ComponentName(app, TranscriptionJobService::class.java)
                val pendingJobs = scheduler.allPendingJobs
                val occupied = pendingJobs.mapTo(HashSet()) { it.id }
                tasks.mapNotNullTo(occupied) { it.jobId }
                val activeUris = tasks.asSequence()
                    .filter { it.isVisibleInActiveScreen }
                    .mapNotNull { it.sourceUri }.toMutableSet()
                activeUris.addAll(WebDavQueue(app).pendingLocalTranscriptionUris())
                pendingJobs.asSequence().filter { it.service == component }
                    .mapNotNull { it.extras.getString(TRANSCRIPTION_URI_EXTRA) }
                    .toCollection(activeUris)
                val retries = tasks.asSequence()
                    .filter { it.kind == TaskKind.LOCAL && it.status == TaskStatus.FAILED && it.sourceUri != null }
                    .sortedBy { it.updatedAt }
                    .associateBy { it.sourceUri }
                for (file in files) {
                    try {
                        val uriString = file.uri.toString()
                        if (uriString.isBlank()) {
                            failed++
                            continue
                        }
                        if (uriString in activeUris) {
                            skipped++
                            continue
                        }
                        if (!overwriteExisting && transcriptExists(app, file)) {
                            skipped++
                            continue
                        }
                        if (!file.uri.toDocumentFile(app).exists()) {
                            failed++
                            continue
                        }
                        val previous = retries[uriString]
                        if (previous?.jobId != null) {
                            val chunks = readLocalCheckpointChunks(app, previous.jobId)
                            val resumed = store.modifyExisting(previous.id) { current ->
                                retryLocalTask(current, chunks, System.currentTimeMillis())
                                    ?.copy(
                                        manual = true,
                                        sourcePath = file.path,
                                        overwrite = overwriteExisting,
                                    ) ?: current
                            }
                            if (resumed?.status == TaskStatus.QUEUED) {
                                createdIds.add(resumed.id)
                                activeUris.add(uriString)
                                continue
                            }
                        }
                        val jobId = allocateLocalJobId(app, prefs, occupied)
                        occupied.add(jobId)
                        val taskId = localTaskId(jobId)
                        val label = labelForRecording(file.path, uriString)
                        val created = TranscriptionTasks.modify(
                            app,
                            taskId,
                            TaskKind.LOCAL,
                            defaultLabel = label,
                            defaultJobId = jobId,
                            defaultSourceUri = uriString,
                            defaultSourcePath = file.path,
                            defaultManual = true,
                            defaultOverwrite = overwriteExisting,
                        ) { it }
                        if (created == null || created.sourceUri != uriString) {
                            failed++
                        } else {
                            createdIds.add(taskId)
                            activeUris.add(uriString)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not enqueue manual transcription (${e.javaClass.simpleName})")
                        failed++
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not enqueue manual transcriptions (${e.javaClass.simpleName})")
                failed = files.size - skipped - createdIds.size
            }

            if (createdIds.isNotEmpty()) {
                try {
                    scheduleLocalQueue(app)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not schedule manual transcriptions (${e.javaClass.simpleName})")
                }
            }

            var queued = 0
            for (id in createdIds) {
                val task = TranscriptionTasks.get(app, id)
                if (task == null || task.status == TaskStatus.FAILED) {
                    failed++
                } else {
                    queued++
                }
            }
            return ManualTranscriptionResult(queued, skipped, failed, false)
        }

        internal fun requestLocalQueue(context: Context, delayMillis: Long = 0L) {
            val app = context.applicationContext
            queueExecutor.schedule({ scheduleLocalQueue(app) }, delayMillis, TimeUnit.MILLISECONDS)
        }

        @Synchronized
        internal fun scheduleLocalQueue(context: Context) {
            val app = context.applicationContext
            if (!isUnlocked(app)) return
            try {
                val lockFile = File(app.noBackupFilesDir, "transcription-scheduler.lock")
                // UI requests and JobService completions can fill the same window from
                // different processes. Replacing a running job would interrupt its inference.
                RandomAccessFile(lockFile, "rw").use { file ->
                    file.channel.lock().use { scheduleLocalJobs(app) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not update transcription queue (${e.javaClass.simpleName})")
            }
        }

        private fun scheduleLocalJobs(app: Context) {
            try {
                val scheduler = app.getSystemService(JobScheduler::class.java)
                val component = ComponentName(app, TranscriptionJobService::class.java)
                val pendingLocalIds = try {
                    scheduler.allPendingJobs.asSequence()
                        .filter {
                            it.service == component && it.id >= 0
                        }
                        .mapTo(mutableSetOf()) { it.id }
                } catch (_: Exception) {
                    return
                }
                val prefs = Preferences(app)
                val store = TranscriptionTaskStore(app)
                val tasks = store.list().map { task ->
                    val id = task.jobId
                    if (task.kind != TaskKind.LOCAL || task.status != TaskStatus.RUNNING ||
                        id == null || id in pendingLocalIds
                    ) {
                        task
                    } else {
                        val chunks = readLocalCheckpointChunks(app, id)
                        store.modifyExisting(task.id) { current ->
                            if (current != task) current else requeueInterruptedLocalTask(
                                current, chunks, System.currentTimeMillis(),
                            )
                        } ?: task
                    }
                }
                val candidates = selectLocalTasksToSchedule(
                    tasks = tasks,
                    pendingLocalJobIds = pendingLocalIds,
                    maxSlots = MAX_PENDING_LOCAL_JOBS,
                    transcriptionEnabled = TranscriptionModel.isTranscriptionEnabled(app),
                )
                for (task in candidates) {
                    val jobId = task.jobId ?: continue
                    val uriString = task.sourceUri ?: continue
                    val path = task.sourcePath ?: ""
                    val extras = PersistableBundle().apply {
                        putString(TRANSCRIPTION_URI_EXTRA, uriString)
                        putString(TRANSCRIPTION_PATH_EXTRA, path)
                        putBoolean(TRANSCRIPTION_MANUAL_EXTRA, task.manual)
                        putBoolean(TRANSCRIPTION_OVERWRITE_EXTRA, task.overwrite)
                    }
                    val job = JobInfo.Builder(jobId, component)
                        .setExtras(extras)
                        .setPersisted(true)
                        .setRequiresBatteryNotLow(true)
                    if (scheduler.schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                        Log.w(TAG, "Could not schedule transcription")
                        markFailedScheduling(app, task.id)
                        notifyFailure(app, jobId)
                    } else {
                        pendingLocalIds.add(jobId)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not update transcription queue (${e.javaClass.simpleName})")
            }
        }

        @Synchronized
        internal fun cancelTask(context: Context, taskId: String) {
            val app = context.applicationContext
            val task = TranscriptionTaskStore(app).get(taskId) ?: return
            if (task.kind != TaskKind.LOCAL || !task.isActive) return
            val jobId = task.jobId ?: task.id.removePrefix("local:").toIntOrNull() ?: return
            val scheduler = app.getSystemService(JobScheduler::class.java)
            markCancelledRecord(
                app,
                taskId,
                jobId,
                task.sourceUri,
                task.sourcePath,
                task.manual,
            )
            runCatching { scheduler.cancel(jobId) }
            transcriptionCheckpoint(app, jobId).delete()
            requestLocalQueue(app, delayMillis = 300L)
        }

        @Synchronized
        internal fun retryTask(context: Context, taskId: String): Boolean {
            val app = context.applicationContext
            val store = TranscriptionTaskStore(app)
            val task = store.get(taskId) ?: return false
            if (task.kind != TaskKind.LOCAL) return false
            if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELLED) return false
            val jobId = task.jobId ?: task.id.removePrefix("local:").toIntOrNull() ?: return false
            val uriString = task.sourceUri ?: return false
            val path = task.sourcePath ?: return false
            val prefs = Preferences(app)
            if ((!task.manual && !TranscriptionModel.isTranscriptionEnabled(app)) ||
                !TranscriptionModel.isReady(app)
            ) {
                return false
            }
            val scheduler = app.getSystemService(JobScheduler::class.java)
            val component = ComponentName(app, TranscriptionJobService::class.java)
            val duplicateTask = store.list().any { other ->
                other.id != taskId && other.isVisibleInActiveScreen &&
                    other.sourceUri == uriString
            }
            if (duplicateTask || uriString in WebDavQueue(app).pendingLocalTranscriptionUris()) return false
            val duplicateJob = try {
                scheduler.allPendingJobs.any { job ->
                    job.service == component && job.id != jobId &&
                        job.extras.getString(TRANSCRIPTION_URI_EXTRA) == uriString
                }
            } catch (_: Exception) {
                false
            }
            if (duplicateJob) return false

            if (task.status == TaskStatus.CANCELLED) {
                transcriptionCheckpoint(app, jobId).delete()
            }
            runCatching { scheduler.cancel(jobId) }
            val now = System.currentTimeMillis()
            val savedChunks = readLocalCheckpointChunks(app, jobId)
            var claimed = false
            val updated = TranscriptionTasks.modify(
                app,
                taskId,
                TaskKind.LOCAL,
                defaultLabel = task.label,
                defaultJobId = jobId,
                defaultSourceUri = uriString,
                defaultSourcePath = path,
                defaultManual = task.manual,
            ) { current ->
                val retried = retryLocalTask(current, savedChunks, now)
                if (retried != null) {
                    claimed = true
                    retried
                } else {
                    current
                }
            } ?: return false
            if (!claimed || updated.status != TaskStatus.QUEUED) return false
            runCatching {
                app.getSystemService(NotificationManager::class.java).cancel(TAG, jobId)
            }
            requestLocalQueue(app, delayMillis = 300L)
            val result = store.get(taskId)
            return result != null && result.status != TaskStatus.FAILED
        }

        @Synchronized
        fun cancelPending(context: Context, recording: Uri? = null) {
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java)
            val component = ComponentName(app, TranscriptionJobService::class.java)
            val recordingValue = recording?.toString()

            try {
                for (task in TranscriptionTaskStore(app).list()) {
                    if (recordingValue == null) {
                        if (!shouldCancelOnAutomaticDisable(task)) continue
                    } else {
                        if (task.kind != TaskKind.LOCAL || !task.isActive) continue
                        if (task.sourceUri != recordingValue) continue
                    }
                    val jobId = task.jobId ?: task.id.removePrefix("local:").toIntOrNull() ?: continue
                    markCancelledRecord(
                        app,
                        task.id,
                        jobId,
                        task.sourceUri,
                        task.sourcePath,
                        task.manual,
                    )
                    runCatching { scheduler.cancel(jobId) }
                    transcriptionCheckpoint(app, jobId).delete()
                }
            } catch (_: Exception) {
            }

            val pendingJobs = try {
                scheduler.allPendingJobs
            } catch (_: Exception) {
                emptyList()
            }
            for (job in pendingJobs) {
                if (job.service != component) continue
                val jobUri = job.extras.getString(TRANSCRIPTION_URI_EXTRA)
                val manualExtra = try {
                    job.extras.getBoolean(TRANSCRIPTION_MANUAL_EXTRA, false)
                } catch (_: Exception) {
                    false
                }
                if (recordingValue != null) {
                    if (jobUri != recordingValue) continue
                } else {
                    // Preference-off cancellation only cancels automatic local tasks. WebDAV
                    // jobs and manually requested tasks are preserved.
                    if (jobUri == null) continue
                    val taskManual = if (job.id >= 0) {
                        TranscriptionTasks.get(app, localTaskId(job.id))?.manual == true
                    } else {
                        false
                    }
                    if (manualExtra || taskManual) continue
                }
                scheduler.cancel(job.id)
                if (job.id >= 0) {
                    val path = job.extras.getString(TRANSCRIPTION_PATH_EXTRA)
                    markCancelledRecord(
                        app,
                        localTaskId(job.id),
                        job.id,
                        jobUri,
                        path,
                        manualExtra,
                    )
                    transcriptionCheckpoint(app, job.id).delete()
                }
            }
            scheduleLocalQueue(app)
        }
    }
}

typealias ManualTranscriptionResult = TranscriptionJobService.ManualTranscriptionResult
