/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import android.app.ActivityManager
import android.app.DownloadManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import com.chiller3.bcr.R
import com.chiller3.bcr.webdav.WebDavQueue
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

object TranscriptionModel {
    // The original checkpoint, rather than an independently repackaged set of weights.
    private const val REPO = "https://huggingface.co/${QwenAsr.MODEL_REPOSITORY}"
    private const val REVISION = QwenAsr.MODEL_REVISION
    const val MODELS_PAGE = "$REPO/tree/$REVISION"
    const val DOWNLOAD_SIZE_BYTES = 1_880_540_390L
    const val DIRECTORY_NAME = ".qwen-asr-0.6b"

    private const val TAG = "TranscriptionModel"
    private const val KEY_DOWNLOADS = "downloads"
    private val files = listOf(
        ModelFile("vocab.json", 2_776_833, "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910"),
        ModelFile("merges.txt", 1_671_853, "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5"),
        ModelFile("model.safetensors", 1_876_091_704, "79d6cbd4c98c7bbffe9db2edac07f56cd6637d0d5944b27f6c2b8353840323ea"),
    )

    private data class ModelFile(val name: String, val size: Long, val sha256: String)
    private data class DownloadStatus(val state: Int, val downloadedBytes: Long)

    fun isSupported(context: Context): Boolean {
        if (!QwenAsr.isAvailable()) return false
        val memory = ActivityManager.MemoryInfo().also {
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
        }
        return memory.totalMem >= 5L * 1024 * 1024 * 1024
    }

    private fun downloadRoot(context: Context) =
        context.getExternalFilesDir(null)?.let { File(it, DIRECTORY_NAME) }

    private fun installRoot(context: Context) = File(context.noBackupFilesDir, DIRECTORY_NAME)

    fun installedDirectory(context: Context): File? {
        val installed = installRoot(context).resolve(REVISION)
        return installed.takeIf { directory ->
            files.all { directory.resolve(it.name).length() == it.size }
        }
    }

    fun isReady(context: Context) = installedDirectory(context) != null

    private fun preferences(context: Context) =
        context.getSharedPreferences("transcription_model", Context.MODE_PRIVATE)

    private fun downloadIds(context: Context): List<Long> =
        preferences(context).getString(KEY_DOWNLOADS, null)
            ?.split(',')?.map { it.toLong() } ?: emptyList()

    fun downloadId(context: Context): Long? = downloadIds(context).firstOrNull()

    private fun manager(context: Context) = context.getSystemService(DownloadManager::class.java)

    @Synchronized
    fun download(context: Context) {
        check(isSupported(context)) { "On-device transcription is unavailable" }
        if (isReady(context) || downloadId(context) != null) return

        val root = downloadRoot(context) ?: throw IOException("Model storage is unavailable")
        val pending = root.resolve("pending")
        pending.deleteRecursively()
        if (!pending.mkdirs()) throw IOException("Failed to create model directory")
        val internalSpace = context.noBackupFilesDir.usableSpace
        val required = if (Environment.isExternalStorageEmulated(root)) {
            DOWNLOAD_SIZE_BYTES * 2
        } else {
            DOWNLOAD_SIZE_BYTES
        }
        if (internalSpace < required || pending.usableSpace < DOWNLOAD_SIZE_BYTES) {
            throw IOException("Not enough space to download and install the model")
        }

        val dm = manager(context)
        val ids = mutableListOf<Long>()
        try {
            for (file in files) {
                val request = DownloadManager.Request("$REPO/resolve/$REVISION/${file.name}".toUri())
                    .setDestinationUri(Uri.fromFile(pending.resolve(file.name)))
                    .setTitle(context.getString(R.string.transcription_model_download_title))
                    .setDescription(file.name)
                    .setAllowedOverMetered(false)
                    .setAllowedOverRoaming(false)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                ids.add(dm.enqueue(request))
            }
            check(preferences(context).edit()
                .putString(KEY_DOWNLOADS, ids.joinToString(",")).commit()) {
                "Failed to save model download state"
            }
            refresh(context)
        } catch (e: Exception) {
            if (ids.isNotEmpty()) dm.remove(*ids.toLongArray())
            pending.deleteRecursively()
            throw e
        }
    }

    private fun statuses(context: Context, ids: List<Long>): Map<Long, DownloadStatus> =
        manager(context).query(DownloadManager.Query().setFilterById(*ids.toLongArray())).use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val statusIndex = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val bytesIndex = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            buildMap {
                while (cursor.moveToNext()) {
                    put(cursor.getLong(idIndex), DownloadStatus(cursor.getInt(statusIndex), cursor.getLong(bytesIndex)))
                }
            }
        }

    fun downloadProgress(context: Context): Int? {
        val ids = downloadIds(context)
        if (ids.isEmpty()) return null
        val downloaded = statuses(context, ids).values.sumOf { it.downloadedBytes.coerceAtLeast(0) }
        // Keep a distinction between downloaded and verified/installable.
        return (downloaded * 100 / DOWNLOAD_SIZE_BYTES).toInt().coerceIn(0, 99)
    }

    @Synchronized
    fun cancelDownload(context: Context) {
        val ids = downloadIds(context)
        if (ids.isEmpty()) return
        preferences(context).edit { remove(KEY_DOWNLOADS) }
        manager(context).remove(*ids.toLongArray())
        downloadRoot(context)?.resolve("pending")?.deleteRecursively()
        installRoot(context).resolve("install-${ids.first()}").deleteRecursively()
    }

    @Synchronized
    fun refresh(context: Context) {
        val ids = downloadIds(context)
        if (ids.isEmpty()) return
        if (isReady(context)) {
            cancelDownload(context)
            return
        }
        val states = statuses(context, ids)
        if (states.size != files.size || states.values.any { it.state == DownloadManager.STATUS_FAILED }) {
            cancelDownload(context)
        } else if (states.values.all { it.state == DownloadManager.STATUS_SUCCESSFUL }) {
            TranscriptionModelInstallService.enqueue(context)
        }
    }

    internal fun install(context: Context, stopped: () -> Boolean) {
        val ids = downloadIds(context)
        if (ids.isEmpty() || isReady(context)) return
        val downloads = statuses(context, ids)
        if (downloads.size != files.size || downloads.values.any { it.state != DownloadManager.STATUS_SUCCESSFUL }) {
            return
        }

        val root = installRoot(context)
        val staging = root.resolve("install-${ids.first()}")
        fun checkStopped() {
            if (stopped() || downloadIds(context) != ids) throw InterruptedIOException()
        }

        try {
            val pending = downloadRoot(context)?.resolve("pending")
                ?: throw IOException("Model download storage is unavailable")
            staging.deleteRecursively()
            if (!staging.mkdirs()) throw IOException("Failed to create model installation directory")
            for (file in files) {
                val source = pending.resolve(file.name)
                installFile(source, staging.resolve(file.name), file, ::checkStopped)
            }
            synchronized(this) {
                checkStopped()
                val installed = root.resolve(REVISION)
                installed.deleteRecursively()
                if (!staging.renameTo(installed)) throw IOException("Failed to install the model")
                cancelDownload(context)
            }
            WebDavQueue(context).schedule()
        } catch (_: InterruptedIOException) {
            // A stopped job can retry from the original DownloadManager files.
        } catch (e: Exception) {
            Log.w(TAG, "Model installation failed", e)
            synchronized(this) {
                if (downloadIds(context) == ids) cancelDownload(context)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun installFile(
        source: File,
        target: File,
        file: ModelFile,
        checkStopped: () -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        target.outputStream().use { output ->
            source.inputStream().use { input ->
                val buffer = ByteArray(1024 * 1024)
                var copied = 0L
                while (true) {
                    checkStopped()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    if (copied > file.size) throw IOException("Unexpected model file size")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            val checksum = digest.digest().joinToString("") { "%02x".format(it) }
            if (target.length() != file.size || checksum != file.sha256) {
                throw IOException("Downloaded ${file.name} does not match the official checkpoint")
            }
            output.fd.sync()
        }
    }
}

/** Keep the process alive while checking and installing the downloaded weights. */
class TranscriptionModelInstallService : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private var cancelled: AtomicBoolean? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = AtomicBoolean()
        cancelled = stopped
        thread(name = "Install Qwen3-ASR model") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                synchronized(installLock) {
                    if (!stopped.get()) TranscriptionModel.install(this, stopped::get)
                }
            } finally {
                handler.post {
                    if (cancelled === stopped) {
                        cancelled = null
                        jobFinished(params, false)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancelled?.set(true)
        cancelled = null
        return true
    }

    companion object {
        private const val JOB_ID = Int.MAX_VALUE
        private val installLock = Any()

        fun enqueue(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, TranscriptionModelInstallService::class.java))
                .setPersisted(true)
                .build()
            scheduler.schedule(job)
        }
    }
}

class TranscriptionDownloadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
            TranscriptionModel.refresh(context)
        }
    }
}
