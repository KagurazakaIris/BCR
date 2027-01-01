// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import android.content.ContentResolver
import android.content.Context
import android.provider.DocumentsContract
import android.util.AtomicFile
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.net.toFile
import androidx.core.net.toUri
import com.chiller3.bcr.Notifications
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.extension.getExtensionFromMimeTypeCompat
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.transcription.TranscriptionOutput
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

@Serializable
internal data class WebDavLocalRecording(val uri: String, val path: String) {
    fun existingTranscript(context: Context): String? {
        val transcript = TranscriptionOutput.forRecording(context, uri.toUri(), path)?.existing()
            ?: return null
        return context.contentResolver.openInputStream(transcript.uri)?.bufferedReader()?.use {
            it.readText()
        }
    }

    fun publishTranscript(context: Context, text: String, stopped: () -> Boolean) {
        val recording = uri.toUri()
        val present = if (recording.scheme == ContentResolver.SCHEME_FILE) {
            recording.toFile().exists()
        } else {
            context.contentResolver.query(
                recording, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null,
            )?.use { it.moveToFirst() } ?: throw IOException("Could not check the local recording")
        }
        if (!present) return
        val output = TranscriptionOutput.forRecording(context, recording, path)
            ?: throw IOException("Could not open the local recording folder")
        // The queue keeps the full transcript until this check succeeds, including after a
        // provider is interrupted partway through a write.
        if (existingTranscript(context) != text) {
            output.write(context, text, stopped, overwrite = true)
            if (existingTranscript(context) != text) throw IOException("Incomplete local transcript")
        }
    }
}

internal object WebDavRecording {
    private const val TAG = "WebDavRecording"
    private const val DEFERRED_UPLOAD = ".bcr-webdav-upload"

    /**
     * Take a private copy of a finished local recording. Null means no upload was queued;
     * otherwise the result indicates whether the queue will also transcribe the recording.
     */
    fun enqueue(
        context: Context,
        audio: OutputFile,
        metadata: OutputFile?,
        recordedDestination: String? = null,
    ): Boolean? {
        val queue = WebDavQueue(context)
        var draft: WebDavQueue.Draft? = null
        try {
            if (Preferences(context).isDeviceProtectedRecording(audio.uri)) {
                val destination = queue.enabledDeviceDestination() ?: return null
                val marker = deferredUpload(audio.uri.toFile())
                val output = marker.startWrite()
                try {
                    output.write(destination.encodeToByteArray())
                    marker.finishWrite(output)
                } catch (e: Exception) {
                    marker.failWrite(output)
                    throw e
                }
                return null
            }
            draft = queue.newUploadCopyDraft(recordedDestination) ?: return null
            val basename = audio.path.substringAfterLast('/')
            val files = listOfNotNull(
                copyForUpload(context, draft.directory, audio, "audio", basename),
                metadata?.let { copyForUpload(context, draft.directory, it, "metadata", basename) },
            )
            return queue.commit(draft, files, WebDavLocalRecording(audio.uri.toString(), audio.path))
        } catch (e: Exception) {
            Log.w(TAG, "Could not queue an upload copy (${e.javaClass.simpleName})")
            // The original recording remains in local storage.
            draft?.let { runCatching { queue.abandon(it) } }
            Notifications(context).notifyWebDav(R.string.webdav_notification_queue_error, failed = true)
            return null
        }
    }

    fun deferredUpload(audio: File) = AtomicFile(File(audio.path + DEFERRED_UPLOAD))

    fun isDeferredUploadMarker(file: File): Boolean =
        file.name.endsWith(DEFERRED_UPLOAD) || file.name.endsWith("$DEFERRED_UPLOAD.new") ||
                file.name.endsWith("$DEFERRED_UPLOAD.bak")

    private fun copyForUpload(
        context: Context,
        directory: File,
        source: OutputFile,
        stagingName: String,
        basename: String,
    ): WebDavQueue.Attachment {
        val sourceExtension = source.toDocumentFile(context).name?.substringAfterLast('.', "")
        val extension = sourceExtension?.takeIf {
            it.isNotEmpty() && it.all(Char::isLetterOrDigit)
        } ?: MimeTypeMap.getSingleton().getExtensionFromMimeTypeCompat(source.mimeType)
        val name = if (extension.isNullOrEmpty()) stagingName else "$stagingName.$extension"
        val target = File(directory, name)
        val input = context.contentResolver.openInputStream(source.uri)
            ?: throw IOException("Could not open the local recording")
        input.use {
            target.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        return WebDavQueue.Attachment(target, basename, source.mimeType)
    }
}
