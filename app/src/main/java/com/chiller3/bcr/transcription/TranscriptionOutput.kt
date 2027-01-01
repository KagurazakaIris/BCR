/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import androidx.core.net.toFile
import androidx.documentfile.provider.DocumentFile
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.extension.createFileCompat
import com.chiller3.bcr.extension.findFileFast
import com.chiller3.bcr.extension.findNestedFile
import com.chiller3.bcr.extension.toDocumentFile
import com.chiller3.bcr.output.OutputFilenameGenerator
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException

internal class TranscriptionOutput private constructor(
    private val audio: DocumentFile,
    private val parent: DocumentFile,
    private val baseName: String,
) {
    private val name = "$baseName.transcript.txt"

    fun existing(): DocumentFile? = parent.findFileFast(name)

    fun delete() {
        if (parent.uri.scheme == ContentResolver.SCHEME_FILE) {
            AtomicFile(File(parent.uri.toFile(), name)).delete()
        } else {
            existing()?.delete()
        }
    }

    fun write(
        context: Context,
        text: String,
        stopped: () -> Boolean,
        overwrite: Boolean = false,
    ): DocumentFile? {
        fun checkStopped() {
            if (stopped() || !audio.exists()) throw InterruptedIOException()
        }

        checkStopped()
        val current = existing()
        if (current != null && !overwrite) return null
        val bytes = text.toByteArray(Charsets.UTF_8)

        if (parent.uri.scheme == ContentResolver.SCHEME_FILE) {
            val directory = parent.uri.toFile()
            val target = File(directory, name)
            val temp = File(directory, ".$name.${System.nanoTime()}.tmp")
            try {
                FileOutputStream(temp).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                checkStopped()
                if (target.exists() && !overwrite) return null
                if (!temp.renameTo(target)) throw IOException("Could not publish the transcript")
                if (!target.isFile) throw IOException("Could not publish the transcript")
                return DocumentFile.fromFile(target)
            } finally {
                if (temp.exists()) temp.delete()
            }
        }

        if (current != null) {
            val temp = parent.createFileCompat(MIME_TYPE, "$baseName.transcript.tmp")
                ?: throw IOException("Could not create transcript")
            var published = false
            try {
                val stream = context.contentResolver.openOutputStream(temp.uri, "wt")
                    ?: throw IOException("Could not open transcript for writing")
                stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                checkStopped()
                if (temp.renameTo(name) && temp.name == name) {
                    published = true
                    return temp
                }
                // Some providers auto-rename a conflicting document instead of replacing it.
                // The text was fully written and checked above, so only now truncate the old
                // document in place.
                val existingStream = context.contentResolver.openOutputStream(current.uri, "wt")
                    ?: throw IOException("Could not open transcript for writing")
                existingStream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                return current
            } catch (e: Exception) {
                temp.delete()
                throw e
            } finally {
                if (!published && temp.exists()) temp.delete()
            }
        }

        // The text is fully assembled before opening the SAF document. Avoid a second copy
        // under a temporary name in a folder that may be synced by the user's provider.
        val output = parent.createFileCompat(MIME_TYPE, "$baseName.transcript")
            ?: throw IOException("Could not create transcript")
        try {
            if (output.name != name) {
                if (!output.renameTo(name) || output.name != name) {
                    throw IOException("Could not name transcript")
                }
            }
            val stream = context.contentResolver.openOutputStream(output.uri, "wt")
                ?: throw IOException("Could not open transcript for writing")
            stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
            checkStopped()
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    companion object {
        const val MIME_TYPE = "text/plain"

        fun forRecording(context: Context, uri: Uri, path: String): TranscriptionOutput? {
            val audio = uri.toDocumentFile(context)
            val audioName = audio.name ?: return null
            val parent = when (uri.scheme) {
                ContentResolver.SCHEME_FILE -> DocumentFile.fromFile(uri.toFile().parentFile!!)
                ContentResolver.SCHEME_CONTENT -> {
                    val treeUri = if (DocumentsContract.isTreeUri(uri)) {
                        DocumentsContract.buildTreeDocumentUri(
                            uri.authority, DocumentsContract.getTreeDocumentId(uri),
                        )
                    } else {
                        Preferences(context).outputDir?.takeIf { it.authority == uri.authority }
                            ?: return null
                    }
                    val root = treeUri.toDocumentFile(context)
                    val logicalPath = OutputFilenameGenerator.splitPath(path).dropLast(1)
                    val documentId = DocumentsContract.getDocumentId(uri)
                    // If BCR could not use the configured subdirectory it may have used the
                    // provider's root instead. Check the document identity in both locations.
                    sequenceOf(root.findNestedFile(logicalPath), root).filterNotNull().firstOrNull {
                        val candidate = it.findFileFast(audioName) ?: return@firstOrNull false
                        DocumentsContract.getDocumentId(candidate.uri) == documentId
                    } ?: return null
                }
                else -> return null
            }
            return TranscriptionOutput(audio, parent, audioName.substringBeforeLast('.'))
        }
    }
}
