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

    fun write(context: Context, text: String, stopped: () -> Boolean): DocumentFile? {
        fun checkStopped() {
            if (stopped() || !audio.exists()) throw InterruptedIOException()
        }

        checkStopped()
        if (existing() != null) return null

        if (parent.uri.scheme == ContentResolver.SCHEME_FILE) {
            val target = File(parent.uri.toFile(), name)
            val file = AtomicFile(target)
            val stream = file.startWrite()
            try {
                stream.write(text.toByteArray(Charsets.UTF_8))
                checkStopped()
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
            if (stopped() || !audio.exists()) {
                file.delete()
                return null
            }
            if (!target.isFile) throw IOException("Could not publish the transcript")
            return DocumentFile.fromFile(target)
        }

        // The text is fully assembled before opening the SAF document. Avoid a second copy
        // under a temporary name in a folder that may be synced by the user's provider.
        val output = parent.createFileCompat(MIME_TYPE, "$baseName.transcript")
            ?: throw IOException("Could not create transcript")
        try {
            if (output.name != name && !output.renameTo(name)) {
                throw IOException("Could not name transcript")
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
