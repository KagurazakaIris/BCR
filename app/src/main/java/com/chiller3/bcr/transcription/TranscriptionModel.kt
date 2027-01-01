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
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.webdav.WebDavQueue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

object TranscriptionModel {
    private const val TAG = "TranscriptionModel"

    const val QWEN_DIRECTORY_NAME = ".qwen-asr-0.6b"
    val EXTERNAL_DIRECTORY_NAMES = setOf(QWEN_DIRECTORY_NAME, TinyAsrModels.DIRECTORY_NAME)

    const val QWEN_DOWNLOAD_SIZE_BYTES = 1_880_540_390L

    private const val QWEN_REPO = "https://huggingface.co/${QwenAsr.MODEL_REPOSITORY}"
    private const val QWEN_REVISION = QwenAsr.MODEL_REVISION
    private const val KEY_DOWNLOADS = "downloads"
    private const val KEY_DOWNLOAD_ENGINE = "download_engine"
    private const val KEY_DOWNLOAD_KEY = "download_key"
    private const val KEY_DOWNLOAD_TOTAL = "download_total"
    private const val TINYASR_MARKER = ".verified"

    private val qwenFiles = listOf(
        ModelFile(
            name = "vocab.json",
            url = "$QWEN_REPO/resolve/$QWEN_REVISION/vocab.json",
            size = 2_776_833,
            sha256 = "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910",
            installedName = "vocab.json",
            compressed = false,
            unpackedSize = 2_776_833,
        ),
        ModelFile(
            name = "merges.txt",
            url = "$QWEN_REPO/resolve/$QWEN_REVISION/merges.txt",
            size = 1_671_853,
            sha256 = "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5",
            installedName = "merges.txt",
            compressed = false,
            unpackedSize = 1_671_853,
        ),
        ModelFile(
            name = "model.safetensors",
            url = "$QWEN_REPO/resolve/$QWEN_REVISION/model.safetensors",
            size = 1_876_091_704,
            sha256 = "79d6cbd4c98c7bbffe9db2edac07f56cd6637d0d5944b27f6c2b8353840323ea",
            installedName = "model.safetensors",
            compressed = false,
            unpackedSize = 1_876_091_704,
        ),
    )

    data class ModelFile(
        val name: String,
        val url: String,
        val size: Long,
        val sha256: String,
        val installedName: String,
        val compressed: Boolean,
        val unpackedSize: Long,
    )

    private data class Target(
        val engine: TranscriptionEngine,
        val key: String,
        val files: List<ModelFile>,
        val downloadBytes: Long,
        val installBytes: Long,
        val marker: String?,
    )

    private data class TargetLanguage(
        val target: Target,
        val languageCode: String?,
    )

    private data class ActiveDownload(
        val ids: List<Long>,
        val engine: TranscriptionEngine,
        val key: String,
        val totalBytes: Long,
    )

    data class DownloadState(
        val engine: TranscriptionEngine,
        val key: String,
        val progress: Int,
    )

    private data class DownloadStatus(val state: Int, val downloadedBytes: Long)

    private data class SelectionSnapshot(
        val selected: SelectedTranscriptionModel,
        val enabled: Boolean?,
    )

    fun selected(context: Context): SelectedTranscriptionModel {
        readSelectionSnapshot(context)?.selected?.let { return it }
        val prefs = Preferences(context)
        val engine = prefs.transcriptionEngine
        val language = when (engine) {
            TranscriptionEngine.QWEN -> prefs.qwenLanguage?.takeIf { it in QwenAsr.KNOWN_LANGUAGES }
            TranscriptionEngine.TINYASR -> TinyAsrModels.normalizeLanguage(prefs.tinyAsrLanguage)
                ?: TinyAsrModels.defaultLanguage()
        }
        return SelectedTranscriptionModel(engine, language)
    }

    fun isTranscriptionEnabled(context: Context): Boolean =
        readSelectionSnapshot(context)?.enabled ?: Preferences(context).transcriptionEnabled

    private fun readSelectionSnapshot(context: Context): SelectionSnapshot? = try {
        val file = File(
            context.createDeviceProtectedStorageContext().filesDir,
            "transcription-selection",
        )
        if (!file.isFile) {
            null
        } else {
            val lines = file.readLines()
            if (lines.size < 3) {
                null
            } else {
                val engine = TranscriptionEngine.fromPref(lines[0].takeIf { it.isNotBlank() })
                val language = when (engine) {
                    TranscriptionEngine.QWEN -> lines[1].takeIf { it.isNotBlank() }
                        ?.takeIf { it in QwenAsr.KNOWN_LANGUAGES }
                    TranscriptionEngine.TINYASR -> TinyAsrModels.normalizeLanguage(
                        lines[2].takeIf { it.isNotBlank() },
                    ) ?: TinyAsrModels.defaultLanguage()
                }
                val enabled = lines.getOrNull(3)?.let { value ->
                    when (value) {
                        "1" -> true
                        "0" -> false
                        else -> null
                    }
                }
                SelectionSnapshot(SelectedTranscriptionModel(engine, language), enabled)
            }
        }
    } catch (_: Exception) {
        null
    }

    fun isSupported(context: Context, engine: TranscriptionEngine): Boolean = when (engine) {
        TranscriptionEngine.QWEN -> {
            if (!QwenAsr.isAvailable()) {
                false
            } else {
                val memory = ActivityManager.MemoryInfo().also {
                    context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
                }
                memory.totalMem >= 5L * 1024 * 1024 * 1024
            }
        }
        TranscriptionEngine.TINYASR -> TinyAsr.isAvailable()
    }

    fun isSupported(context: Context): Boolean = isSupported(context, Preferences(context).transcriptionEngine)

    fun downloadKey(engine: TranscriptionEngine, language: String?): String = when (engine) {
        TranscriptionEngine.QWEN -> "qwen"
        TranscriptionEngine.TINYASR -> {
            val code = TinyAsrModels.normalizeLanguage(language) ?: TinyAsrModels.defaultLanguage()
            TinyAsrModels.packForLanguage(code)?.id ?: code
        }
    }

    fun downloadSizeBytes(engine: TranscriptionEngine, language: String?): Long =
        targetForLanguage(engine, language)?.target?.downloadBytes ?: 0L

    fun modelsPage(engine: TranscriptionEngine): String = when (engine) {
        TranscriptionEngine.QWEN -> QwenAsr.MODELS_PAGE
        TranscriptionEngine.TINYASR -> TinyAsrModels.MODELS_PAGE
    }

    private fun qwenTarget() = Target(
        engine = TranscriptionEngine.QWEN,
        key = "qwen",
        files = qwenFiles,
        downloadBytes = qwenFiles.sumOf { it.size },
        installBytes = qwenFiles.sumOf { it.unpackedSize },
        marker = null,
    )

    private fun tinyTarget(pack: TinyAsrModels.Pack): Target {
        val helpers = listOf(TinyAsrModels.vad, TinyAsrModels.para)
        val files = listOf(
            ModelFile(
                name = pack.path.substringAfterLast('/'),
                url = pack.url,
                size = pack.size,
                sha256 = pack.sha256,
                installedName = TinyAsr.ASR_FILE,
                compressed = true,
                unpackedSize = pack.unpackedSize,
            ),
        ) + helpers.map { helper ->
            val installedName = if (helper === TinyAsrModels.vad) {
                TinyAsr.VAD_FILE
            } else {
                TinyAsr.PARA_FILE
            }
            ModelFile(
                name = helper.path.substringAfterLast('/'),
                url = helper.url,
                size = helper.size,
                sha256 = helper.sha256,
                installedName = installedName,
                compressed = true,
                unpackedSize = helper.unpackedSize,
            )
        }
        return Target(
            engine = TranscriptionEngine.TINYASR,
            key = pack.id,
            files = files,
            downloadBytes = files.sumOf { it.size },
            installBytes = files.sumOf { it.unpackedSize },
            marker = listOf(pack.sha256, TinyAsrModels.vad.sha256, TinyAsrModels.para.sha256)
                .joinToString(":"),
        )
    }

    private fun targetForLanguage(
        engine: TranscriptionEngine,
        language: String?,
    ): TargetLanguage? = when (engine) {
        TranscriptionEngine.QWEN -> TargetLanguage(qwenTarget(), null)
        TranscriptionEngine.TINYASR -> {
            val code = TinyAsrModels.normalizeLanguage(language) ?: TinyAsrModels.defaultLanguage()
            TinyAsrModels.packForLanguage(code)?.let { TargetLanguage(tinyTarget(it), code) }
        }
    }

    private fun targetForKey(engine: TranscriptionEngine, key: String): Target? = when (engine) {
        TranscriptionEngine.QWEN -> qwenTarget().takeIf { key == "qwen" }
        TranscriptionEngine.TINYASR -> TinyAsrModels.packs.firstOrNull { it.id == key }?.let(::tinyTarget)
    }

    private fun downloadRoot(context: Context, engine: TranscriptionEngine): File? {
        val name = when (engine) {
            TranscriptionEngine.QWEN -> QWEN_DIRECTORY_NAME
            TranscriptionEngine.TINYASR -> TinyAsrModels.DIRECTORY_NAME
        }
        return context.getExternalFilesDir(null)?.let { File(it, name) }
    }

    private fun installRoot(context: Context, engine: TranscriptionEngine): File {
        val name = when (engine) {
            TranscriptionEngine.QWEN -> QWEN_DIRECTORY_NAME
            TranscriptionEngine.TINYASR -> TinyAsrModels.DIRECTORY_NAME
        }
        return File(context.noBackupFilesDir, name)
    }

    private fun targetDirectory(context: Context, target: Target): File = when (target.engine) {
        TranscriptionEngine.QWEN -> installRoot(context, target.engine).resolve(QWEN_REVISION)
        TranscriptionEngine.TINYASR -> installRoot(context, target.engine).resolve("packs").resolve(target.key)
    }

    private fun Target.installed(context: Context, directory: File): Boolean {
        if (!directory.isDirectory) return false
        if (!files.all { File(directory, it.installedName).let { file -> file.isFile && file.length() == it.unpackedSize } }) {
            return false
        }
        return if (engine == TranscriptionEngine.TINYASR) {
            val markerFile = File(directory, TINYASR_MARKER)
            markerFile.isFile && runCatching { markerFile.readText() }.getOrNull() == marker
        } else {
            true
        }
    }

    fun isReady(context: Context, engine: TranscriptionEngine, language: String?): Boolean {
        val target = targetForLanguage(engine, language)?.target ?: return false
        return target.installed(context, targetDirectory(context, target))
    }

    fun isReady(context: Context): Boolean = selected(context).let {
        isReady(context, it.engine, it.language)
    }

    fun installedDirectory(context: Context): File? = installedDirectory(context, selected(context))

    fun installedDirectory(context: Context, model: SelectedTranscriptionModel): File? {
        val target = targetForLanguage(model.engine, model.language)?.target ?: return null
        val directory = targetDirectory(context, target)
        return directory.takeIf { target.installed(context, it) }
    }

    fun createRecognizer(
        model: SelectedTranscriptionModel,
        directory: File,
        tinyAsrThreads: Int = 0,
    ): TranscriptionRecognizer = when (model.engine) {
        TranscriptionEngine.QWEN -> QwenAsr(directory, model.language)
        TranscriptionEngine.TINYASR -> TinyAsr(
            directory,
            model.language ?: TinyAsrModels.defaultLanguage(),
            tinyAsrThreads,
        )
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences("transcription_model", Context.MODE_PRIVATE)

    private fun parseIds(value: String?): List<Long> =
        value?.split(',')?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()

    private fun readActive(context: Context): ActiveDownload? {
        val prefs = preferences(context)
        val ids = parseIds(prefs.getString(KEY_DOWNLOADS, null))
        if (ids.isEmpty()) return null
        val engine = TranscriptionEngine.fromPref(prefs.getString(KEY_DOWNLOAD_ENGINE, null))
        var key = prefs.getString(KEY_DOWNLOAD_KEY, null)
        if (key.isNullOrBlank()) {
            if (engine == TranscriptionEngine.QWEN) {
                key = "qwen"
            } else {
                return null
            }
        }
        val total = prefs.getLong(KEY_DOWNLOAD_TOTAL, 0L).takeIf { it > 0L }
            ?: targetForKey(engine, key)?.downloadBytes
            ?: 0L
        return ActiveDownload(ids, engine, key, total)
    }

    fun activeDownload(context: Context): DownloadState? {
        val active = readActive(context) ?: return null
        val downloaded = statuses(context, active.ids).values.sumOf { it.downloadedBytes.coerceAtLeast(0) }
        val total = active.totalBytes.takeIf { it > 0L } ?: 1L
        return DownloadState(
            engine = active.engine,
            key = active.key,
            progress = (downloaded * 100 / total).toInt().coerceIn(0, 99),
        )
    }

    fun isDownloading(context: Context, engine: TranscriptionEngine, language: String?): Boolean {
        val active = activeDownload(context) ?: return false
        return active.engine == engine && active.key == downloadKey(engine, language)
    }

    fun downloadProgress(context: Context): Int? = activeDownload(context)?.progress

    private fun manager(context: Context) = context.getSystemService(DownloadManager::class.java)

    @Synchronized
    fun download(context: Context, engine: TranscriptionEngine, language: String?) {
        val model = SelectedTranscriptionModel(
            engine,
            when (engine) {
                TranscriptionEngine.QWEN -> language
                TranscriptionEngine.TINYASR -> TinyAsrModels.normalizeLanguage(language)
                    ?: TinyAsrModels.defaultLanguage()
            },
        )
        check(isSupported(context, engine)) { "On-device transcription is unavailable" }
        val targetLanguage = targetForLanguage(engine, model.language)
            ?: throw IOException("Transcription language is unavailable")
        val target = targetLanguage.target
        if (isReadyInternal(context, target)) return

        val existing = readActive(context)
        if (existing != null) {
            if (existing.engine == target.engine && existing.key == target.key) return
            cancelDownload(context)
        }

        val root = downloadRoot(context, engine) ?: throw IOException("Model storage is unavailable")
        val pending = root.resolve("pending")
        pending.deleteRecursively()
        if (!pending.mkdirs()) throw IOException("Failed to create model directory")
        val internalRequired = target.installBytes +
            if (Environment.isExternalStorageEmulated(root)) target.downloadBytes else 0L
        if (context.noBackupFilesDir.usableSpace < internalRequired ||
            pending.usableSpace < target.downloadBytes
        ) {
            throw IOException("Not enough space to download and install the model")
        }

        val dm = manager(context)
        val ids = mutableListOf<Long>()
        try {
            val title = when (engine) {
                TranscriptionEngine.QWEN -> context.getString(R.string.transcription_model_download_title)
                TranscriptionEngine.TINYASR -> context.getString(
                    R.string.transcription_tinyasr_download_title,
                    TinyAsrModels.displayName(
                        targetLanguage.languageCode ?: TinyAsrModels.defaultLanguage(),
                    ),
                )
            }
            for (file in target.files) {
                val request = DownloadManager.Request(file.url.toUri())
                    .setDestinationUri(Uri.fromFile(pending.resolve(file.name)))
                    .setTitle(title)
                    .setDescription(file.name)
                    .setAllowedOverMetered(false)
                    .setAllowedOverRoaming(false)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                ids.add(dm.enqueue(request))
            }
            check(preferences(context).edit()
                .putString(KEY_DOWNLOADS, ids.joinToString(","))
                .putString(KEY_DOWNLOAD_ENGINE, engine.prefValue)
                .putString(KEY_DOWNLOAD_KEY, target.key)
                .putLong(KEY_DOWNLOAD_TOTAL, target.downloadBytes)
                .commit()) {
                "Failed to save model download state"
            }
            refresh(context)
        } catch (e: Exception) {
            if (ids.isNotEmpty()) dm.remove(*ids.toLongArray())
            pending.deleteRecursively()
            clearDownloadState(context)
            throw e
        }
    }

    private fun isReadyInternal(context: Context, target: Target): Boolean =
        target.installed(context, targetDirectory(context, target))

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

    private fun clearDownloadState(context: Context) {
        preferences(context).edit(commit = true) {
            remove(KEY_DOWNLOADS)
            remove(KEY_DOWNLOAD_ENGINE)
            remove(KEY_DOWNLOAD_KEY)
            remove(KEY_DOWNLOAD_TOTAL)
        }
    }

    @Synchronized
    fun cancelDownload(context: Context) {
        val prefs = preferences(context)
        val rawIds = parseIds(prefs.getString(KEY_DOWNLOADS, null))
        val engine = TranscriptionEngine.fromPref(prefs.getString(KEY_DOWNLOAD_ENGINE, null))
        if (rawIds.isNotEmpty()) {
            runCatching { manager(context).remove(*rawIds.toLongArray()) }
        }
        clearDownloadState(context)
        if (rawIds.isNotEmpty()) {
            downloadRoot(context, engine)?.resolve("pending")?.deleteRecursively()
            installRoot(context, engine).resolve("install-${rawIds.first()}").deleteRecursively()
        }
    }

    @Synchronized
    fun refresh(context: Context) {
        val active = readActive(context) ?: return
        val target = targetForKey(active.engine, active.key)
        if (target == null || isReadyInternal(context, target)) {
            cancelDownload(context)
            return
        }
        val states = statuses(context, active.ids)
        if (states.size != target.files.size || states.values.any { it.state == DownloadManager.STATUS_FAILED }) {
            cancelDownload(context)
        } else if (states.values.all { it.state == DownloadManager.STATUS_SUCCESSFUL }) {
            TranscriptionModelInstallService.enqueue(context)
        }
    }

    internal fun install(context: Context, stopped: () -> Boolean) {
        val active = readActive(context) ?: return
        val target = targetForKey(active.engine, active.key) ?: run {
            cancelDownload(context)
            return
        }
        if (isReadyInternal(context, target)) {
            cancelDownload(context)
            return
        }
        val downloads = statuses(context, active.ids)
        if (downloads.size != target.files.size ||
            downloads.values.any { it.state != DownloadManager.STATUS_SUCCESSFUL }
        ) {
            return
        }

        val root = installRoot(context, active.engine)
        val staging = root.resolve("install-${active.ids.first()}")
        fun checkStopped() {
            if (stopped() || readActive(context)?.ids != active.ids) throw InterruptedIOException()
        }

        try {
            val pending = downloadRoot(context, active.engine)?.resolve("pending")
                ?: throw IOException("Model download storage is unavailable")
            staging.deleteRecursively()
            if (!staging.mkdirs()) throw IOException("Failed to create model installation directory")
            for (file in target.files) {
                val source = pending.resolve(file.name)
                installFile(source, staging.resolve(file.installedName), file, ::checkStopped)
            }
            if (active.engine == TranscriptionEngine.TINYASR) {
                val markerBytes = (target.marker ?: "").toByteArray(Charsets.UTF_8)
                val markerFile = staging.resolve(TINYASR_MARKER)
                FileOutputStream(markerFile).use { output ->
                    output.write(markerBytes)
                    output.fd.sync()
                }
            }
            synchronized(this) {
                checkStopped()
                val installed = targetDirectory(context, target)
                val parent = installed.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Failed to create model installation directory")
                }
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
                if (readActive(context)?.ids == active.ids) cancelDownload(context)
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
        if (!file.compressed) {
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
            return
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var compressedBytes = 0L
        source.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                checkStopped()
                val count = input.read(buffer)
                if (count < 0) break
                compressedBytes += count
                if (compressedBytes > file.size) throw IOException("Unexpected model file size")
                digest.update(buffer, 0, count)
            }
        }
        val checksum = digest.digest().joinToString("") { "%02x".format(it) }
        if (compressedBytes != file.size || checksum != file.sha256) {
            throw IOException("Downloaded ${file.name} does not match the official checkpoint")
        }

        GZIPInputStream(source.inputStream().buffered()).use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(1024 * 1024)
                var unpackedBytes = 0L
                while (true) {
                    checkStopped()
                    val count = input.read(buffer)
                    if (count < 0) break
                    unpackedBytes += count
                    if (unpackedBytes > file.unpackedSize) {
                        throw IOException("Unexpected model file size")
                    }
                    output.write(buffer, 0, count)
                }
                if (unpackedBytes != file.unpackedSize) {
                    throw IOException("Unexpected model file size")
                }
                output.fd.sync()
            }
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
        thread(name = "Install speech model") {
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
