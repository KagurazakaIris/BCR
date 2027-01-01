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
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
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
        executor.execute {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                if (!cancelled.get()) transcribe(params, cancelled::get)
            } catch (_: InterruptedIOException) {
                // The scheduler can stop us between chunks. The checkpoint stays available.
            } catch (e: Exception) {
                // Log the type only: MediaExtractor and SAF errors can contain the recording URI.
                Log.w(TAG, "Transcription failed (${e.javaClass.simpleName})")
                if (!cancelled.get()) notifyResult(params.jobId, null)
            } catch (e: LinkageError) {
                Log.e(TAG, "Could not load the offline transcription engine", e)
                if (!cancelled.get()) notifyResult(params.jobId, null)
            } finally {
                handler.post {
                    if (stopped[params.jobId] === cancelled) {
                        stopped.remove(params.jobId)
                        checkpoint(this, params.jobId).delete()
                        jobFinished(params, false)
                    } else if (getSystemService(JobScheduler::class.java).getPendingJob(params.jobId) == null) {
                        checkpoint(this, params.jobId).delete()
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
        val uri = params.extras.getString(EXTRA_URI)!!.toUri()
        val path = params.extras.getString(EXTRA_PATH)!!
        if (!uri.toDocumentFile(this).exists()) return
        val output = TranscriptionOutput.forRecording(this, uri, path)
            ?: throw IllegalStateException("Could not locate the recording's output folder")
        if (output.existing() != null) return

        val directory = TranscriptionModel.installedDirectory(this)
            ?: throw FileNotFoundException("Offline transcription model is missing")
        val checkpoint = checkpoint(this, params.jobId)
        val progress = try {
            JSONObject(checkpoint.readFully().toString(Charsets.UTF_8))
        } catch (_: FileNotFoundException) {
            JSONObject()
        }
        val completed = progress.optInt("chunks")
        val transcript = StringBuilder(progress.optString("text"))
        var chunks = 0
        var model: QwenAsr? = null
        try {
            RecordingPcm.read(this, uri, stopped) { samples ->
                if (++chunks > completed) {
                    if (samples.any { abs(it) > 0.001f }) {
                        val engine = model ?: QwenAsr(directory).also { model = it }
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
                }
            }
        } finally {
            model?.close()
        }
        val result = output.write(this, transcript.toString(), stopped) ?: return
        notifyResult(params.jobId, result.uri)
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
        private const val EXTRA_URI = "uri"
        private const val EXTRA_PATH = "path"
        // Keep only one native inference context alive, including across JobService restarts.
        private val executor = Executors.newSingleThreadExecutor()

        private fun checkpointDir(context: Context) = File(context.cacheDir, "transcription")

        private fun checkpoint(context: Context, id: Int) =
            AtomicFile(File(checkpointDir(context), "$id.json"))

        fun enqueue(context: Context, file: OutputFile) {
            val prefs = Preferences(context)
            if (!prefs.transcriptionEnabled || !context.getSystemService(UserManager::class.java).isUserUnlocked) return
            if (file.uri.scheme == ContentResolver.SCHEME_FILE &&
                file.uri.toFile().startsWith(prefs.directBootCompletedDir)) return

            try {
                TranscriptionModel.refresh(context)
                if (!TranscriptionModel.isReady(context)) return

                val extras = PersistableBundle().apply {
                    putString(EXTRA_URI, file.uri.toString())
                    putString(EXTRA_PATH, file.path)
                }
                val job = JobInfo.Builder(prefs.nextNotificationId, ComponentName(context, TranscriptionJobService::class.java))
                    .setExtras(extras)
                    .setPersisted(true)
                    .setRequiresBatteryNotLow(true)
                if (context.getSystemService(JobScheduler::class.java).schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "Could not schedule transcription")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule transcription (${e.javaClass.simpleName})")
            }
        }

        fun cancelPending(context: Context, recording: Uri? = null) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, TranscriptionJobService::class.java)
            for (job in scheduler.allPendingJobs) {
                if (job.service == component &&
                    (recording == null || job.extras.getString(EXTRA_URI) == recording.toString())
                ) {
                    scheduler.cancel(job.id)
                    checkpoint(context, job.id).delete()
                }
            }
            if (recording == null) checkpointDir(context).deleteRecursively()
        }
    }
}
