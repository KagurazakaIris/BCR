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
import android.content.ContentResolver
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
import androidx.core.net.toFile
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class TranscriptionJobService : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private val stopped = mutableMapOf<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val cancelled = AtomicBoolean()
        stopped[params.jobId] = cancelled
        val webDav = isWebDavJob(params.jobId)
        executor.execute {
            var retry = false
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                if (!cancelled.get()) {
                    if (webDav) {
                        retry = transcribeWebDav(cancelled::get)
                    } else {
                        transcribe(params, cancelled::get)
                    }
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
                if (!webDav &&
                    TranscriptionTasks.get(this, localTaskId(params.jobId))?.status == TaskStatus.CANCELLED
                ) {
                    transcriptionCheckpoint(this, params.jobId).delete()
                }
                handler.post {
                    if (stopped[params.jobId] === cancelled) {
                        stopped.remove(params.jobId)
                        // Checkpoints are cleared only after completion or explicit cancellation.
                        // Failures and scheduler stops keep them so retry/resume can continue.
                        jobFinished(params, retry && params.jobId != WEBDAV_RECOVERY)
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

    private fun transcribe(params: JobParameters, stopped: () -> Boolean) {
        val uriString = params.extras.getString(TRANSCRIPTION_URI_EXTRA)!!
        val uri = uriString.toUri()
        val path = params.extras.getString(TRANSCRIPTION_PATH_EXTRA)!!
        val taskId = localTaskId(params.jobId)
        if (TranscriptionTasks.get(this, taskId)?.status == TaskStatus.CANCELLED) return
        markLocalRunning(taskId, params.jobId, uriString, path)

        if (!uri.toDocumentFile(this).exists()) {
            markLocalFailed(taskId, "audio_missing")
            return
        }
        val output = TranscriptionOutput.forRecording(this, uri, path)
            ?: throw IllegalStateException("Could not locate the recording's output folder")
        if (output.existing() != null) {
            markLocalCompleted(taskId)
            transcriptionCheckpoint(this, params.jobId).delete()
            return
        }

        val directory = TranscriptionModel.installedDirectory(this)
            ?: throw FileNotFoundException("Offline transcription model is missing")
        val text = transcribeRecording(uri, directory, transcriptionCheckpoint(this, params.jobId), taskId, stopped)
        updateTask(taskId) {
            it.copy(
                status = TaskStatus.RUNNING,
                stage = TaskStage.WRITING_TRANSCRIPT,
                chunkIndex = null,
                errorCode = null,
                updatedAt = System.currentTimeMillis(),
            )
        }
        val result = output.write(this, text, stopped)
        if (stopped()) throw InterruptedIOException()
        if (result == null && output.existing() == null) {
            throw IOException("Could not publish the transcript")
        }
        markLocalCompleted(taskId)
        transcriptionCheckpoint(this, params.jobId).delete()
        if (result != null) {
            notifyResult(params.jobId, result.uri)
        }
    }

    private fun loadLocalCheckpoint(checkpoint: AtomicFile): LocalCheckpoint {
        val raw = try {
            checkpoint.readFully().toString(Charsets.UTF_8)
        } catch (_: FileNotFoundException) {
            return LocalCheckpoint(0, "")
        }
        val parsed = parseLocalCheckpoint(raw)
        if (parsed != null) return parsed
        Log.w(TAG, "Discarding corrupt transcription checkpoint")
        runCatching { checkpoint.delete() }
        return LocalCheckpoint(0, "")
    }

    private fun transcribeWebDav(stopped: () -> Boolean): Boolean {
        val prefs = Preferences(this)
        if (!prefs.transcriptionEnabled) return false
        val queue = WebDavQueue(this)
        if (!queue.hasPendingTranscription()) return false
        TranscriptionModel.refresh(this)
        val directory = TranscriptionModel.installedDirectory(this) ?: return true
        queue.prepareTranscripts(
            stopped = { stopped() || !prefs.transcriptionEnabled },
            transcribe = { taskId, uri, checkpoint, checkStopped ->
                transcribeRecording(uri, directory, checkpoint, taskId, checkStopped)
            },
        )
        return false
    }

    private fun transcribeRecording(
        uri: Uri,
        directory: File,
        checkpoint: AtomicFile,
        taskId: String,
        stopped: () -> Boolean,
    ): String {
        val progress = loadLocalCheckpoint(checkpoint)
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
        var model: QwenAsr? = null
        var totalChunks: Int? = null
        var lastDecodeUpdate = 0L
        try {
            RecordingPcm.read(
                context = this,
                uri = uri,
                cancelled = stopped,
                onProgress = { decoded, total ->
                    totalChunks = RecordingPcm.chunkCount(total)
                    val now = System.currentTimeMillis()
                    if (now - lastDecodeUpdate >= PROGRESS_UPDATE_INTERVAL_MS ||
                        lastDecodeUpdate == 0L
                    ) {
                        lastDecodeUpdate = now
                        updateTask(taskId) { current ->
                            current.copy(
                                status = TaskStatus.RUNNING,
                                stage = TaskStage.DECODING_AUDIO,
                                errorCode = null,
                                decodedSamples = decoded,
                                totalSamples = total,
                                chunksTotal = totalChunks ?: current.chunksTotal,
                                chunkIndex = null,
                                updatedAt = now,
                            )
                        }
                    }
                },
            ) { samples ->
                chunks++
                if (chunks > completed) {
                    if (samples.any { abs(it) > 0.001f }) {
                        val engine = model ?: run {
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
                            QwenAsr(directory).also { model = it }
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
                    val state = JSONObject().put("chunks", chunks).put("text", transcript.toString())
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
            model?.close()
        }
        return transcript.toString()
    }

    private fun updateTask(taskId: String, transform: (TranscriptionTask) -> TranscriptionTask): TranscriptionTask? =
        TranscriptionTasks.modifyExisting(this, taskId, skipIfCancelled = true) { current ->
            if (current.status == TaskStatus.CANCELLED) current else transform(current)
        }

    private fun markLocalRunning(taskId: String, jobId: Int, uri: String, path: String) {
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
            if (!current.isActive) {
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
        private const val WEBDAV_IMMEDIATE = -1
        private const val WEBDAV_RECOVERY = -2
        private const val PROGRESS_UPDATE_INTERVAL_MS = 500L
        // Keep only one native inference context alive, including across JobService restarts.
        private val executor = Executors.newSingleThreadExecutor()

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
                TranscriptionTaskStore(context).list().any { task ->
                    task.kind == TaskKind.LOCAL && task.isActive && task.sourceUri == value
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

        fun enqueue(context: Context, file: OutputFile) {
            val prefs = Preferences(context)
            if (!prefs.transcriptionEnabled || !context.getSystemService(UserManager::class.java).isUserUnlocked) return
            if (file.uri.scheme == ContentResolver.SCHEME_FILE &&
                file.uri.toFile().startsWith(prefs.directBootCompletedDir)) return

            try {
                TranscriptionModel.refresh(context)
                if (!TranscriptionModel.isReady(context)) return

                val jobId = prefs.nextNotificationId
                val uriString = file.uri.toString()
                val taskId = localTaskId(jobId)
                val label = labelForRecording(file.path, uriString)
                TranscriptionTasks.modify(
                    context,
                    taskId,
                    TaskKind.LOCAL,
                    defaultLabel = label,
                    defaultJobId = jobId,
                    defaultSourceUri = uriString,
                    defaultSourcePath = file.path,
                ) { it }

                val extras = PersistableBundle().apply {
                    putString(TRANSCRIPTION_URI_EXTRA, uriString)
                    putString(TRANSCRIPTION_PATH_EXTRA, file.path)
                }
                val job = JobInfo.Builder(jobId, ComponentName(context, TranscriptionJobService::class.java))
                    .setExtras(extras)
                    .setPersisted(true)
                    .setRequiresBatteryNotLow(true)
                if (context.getSystemService(JobScheduler::class.java).schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "Could not schedule transcription")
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
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule transcription (${e.javaClass.simpleName})")
            }
        }

        internal fun cancelTask(context: Context, taskId: String) {
            val task = TranscriptionTaskStore(context).get(taskId) ?: return
            if (task.kind != TaskKind.LOCAL || !task.isActive) return
            val jobId = task.jobId ?: return
            val scheduler = context.getSystemService(JobScheduler::class.java)
            markCancelledRecord(context, taskId, jobId, task.sourceUri, task.sourcePath)
            runCatching { scheduler.cancel(jobId) }
            transcriptionCheckpoint(context, jobId).delete()
        }

        internal fun retryTask(context: Context, taskId: String): Boolean {
            val task = TranscriptionTaskStore(context).get(taskId) ?: return false
            if (task.kind != TaskKind.LOCAL) return false
            if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELLED) return false
            val jobId = task.jobId ?: return false
            val uriString = task.sourceUri ?: return false
            val path = task.sourcePath ?: return false
            val prefs = Preferences(context)
            if (!prefs.transcriptionEnabled || !TranscriptionModel.isReady(context)) return false
            if (task.status == TaskStatus.CANCELLED) {
                transcriptionCheckpoint(context, jobId).delete()
            }
            val now = System.currentTimeMillis()
            val savedChunks = readLocalCheckpointChunks(context, jobId)
            var claimed = false
            val updated = TranscriptionTasks.modify(
                context,
                taskId,
                TaskKind.LOCAL,
                defaultLabel = task.label,
                defaultJobId = jobId,
                defaultSourceUri = uriString,
                defaultSourcePath = path,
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

            val scheduler = context.getSystemService(JobScheduler::class.java)
            val extras = PersistableBundle().apply {
                putString(TRANSCRIPTION_URI_EXTRA, uriString)
                putString(TRANSCRIPTION_PATH_EXTRA, path)
            }
            val job = JobInfo.Builder(jobId, ComponentName(context, TranscriptionJobService::class.java))
                .setExtras(extras)
                .setPersisted(true)
                .setRequiresBatteryNotLow(true)
            if (scheduler.schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                val failedAt = System.currentTimeMillis()
                TranscriptionTasks.modifyExisting(context, taskId, skipIfCancelled = true) { current ->
                    current.copy(
                        status = TaskStatus.FAILED,
                        stage = null,
                        errorCode = "scheduling",
                        finishedAt = failedAt,
                        updatedAt = failedAt,
                    )
                }
                return false
            }
            runCatching {
                context.getSystemService(NotificationManager::class.java).cancel(TAG, jobId)
            }
            return true
        }

        fun cancelPending(context: Context, recording: Uri? = null) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, TranscriptionJobService::class.java)
            val recordingValue = recording?.toString()

            try {
                for (task in TranscriptionTaskStore(context).list()) {
                    if (task.kind != TaskKind.LOCAL || !task.isActive) continue
                    if (recordingValue != null && task.sourceUri != recordingValue) continue
                    val jobId = task.jobId ?: continue
                    markCancelledRecord(context, task.id, jobId, task.sourceUri, task.sourcePath)
                    runCatching { scheduler.cancel(jobId) }
                    transcriptionCheckpoint(context, jobId).delete()
                }
            } catch (_: Exception) {
            }

            for (job in scheduler.allPendingJobs) {
                if (job.service == component &&
                    (recording == null || job.extras.getString(TRANSCRIPTION_URI_EXTRA) == recordingValue)
                ) {
                    if (job.id >= 0) {
                        val uri = job.extras.getString(TRANSCRIPTION_URI_EXTRA)
                        val path = job.extras.getString(TRANSCRIPTION_PATH_EXTRA)
                        markCancelledRecord(context, localTaskId(job.id), job.id, uri, path)
                    }
                    scheduler.cancel(job.id)
                    if (job.id >= 0) transcriptionCheckpoint(context, job.id).delete()
                }
            }
            if (recording == null) transcriptionCheckpointDir(context).deleteRecursively()
        }
    }
}
