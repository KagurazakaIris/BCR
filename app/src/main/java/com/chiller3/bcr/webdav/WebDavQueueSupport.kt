// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import kotlinx.serialization.Serializable
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

internal data class WebDavFailure(
    val reason: String,
    val retryable: Boolean,
)

/**
 * Convert an upload failure into a stable, user-displayable reason. Exception messages are
 * deliberately not persisted because they can contain paths, addresses, or credentials.
 */
internal fun classifyWebDavFailure(error: Throwable, localOperation: Boolean): WebDavFailure =
    when (error) {
        is WebDavClient.VerificationFailure -> WebDavFailure("verification", false)
        is WebDavClient.HttpFailure -> when {
            error.status <= 0 -> WebDavFailure("network", error.retryable)
            else -> WebDavFailure("http:${error.status}", error.retryable)
        }
        is SSLHandshakeException, is SSLPeerUnverifiedException -> WebDavFailure("tls", false)
        is SocketTimeoutException -> WebDavFailure("timeout", true)
        is FileNotFoundException -> WebDavFailure("local", false)
        is IOException -> if (localOperation) {
            WebDavFailure("io", true)
        } else {
            WebDavFailure("network", true)
        }
        else -> WebDavFailure("local", false)
    }

/**
 * Legacy queue entries stored the final output path relative to the output directory, with the
 * audio file extension. The restore API expects path components without the extension.
 */
internal fun legacyRestorePathOrNull(path: String): List<String>? {
    if (path.isBlank() || path.startsWith('/')) return null
    val segments = path.split('/')
    if (segments.isEmpty() || segments.any { component ->
            component.isEmpty() || component == "." || component == ".." ||
                component.any { it == '\\' || it.code < 0x20 || it.code == 0x7f } ||
                component.toByteArray(Charsets.UTF_8).size > 255
        }) {
        return null
    }
    val lastRaw = segments.last()
    val last = lastRaw.substringBeforeLast('.', lastRaw).trim()
    if (last.isBlank()) return null
    return segments.dropLast(1) + last
}

internal fun legacyRestorePath(path: String, audioName: String): List<String> {
    legacyRestorePathOrNull(path)?.let { return it }
    val raw = audioName.substringBeforeLast('.', audioName).trim()
    return listOf(raw.ifBlank { "recording" })
}

internal fun webDavLabel(localPath: String?, audioName: String?, id: String): String? {
    localPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
        val name = path.substringAfterLast('/').substringAfterLast('\\').trim()
        if (name.isNotEmpty()) return name.take(255)
    }
    if (audioName == null) return null
    val dot = audioName.lastIndexOf('.')
    val base = if (dot > 0) audioName.substring(0, dot) else audioName
    val ext = if (dot > 0) audioName.substring(dot) else ""
    val suffix = "-$id"
    val stripped = if (base.endsWith(suffix)) base.dropLast(suffix.length) else base
    return (stripped.ifBlank { base } + ext).take(120)
}

@Serializable
internal data class WebDavCompletedRecord(
    val id: String,
    val label: String?,
    val createdAt: Long,
    val completedAt: Long,
    val fileCount: Int,
)

internal fun addCompletedRecord(
    existing: List<WebDavCompletedRecord>,
    record: WebDavCompletedRecord,
    limit: Int,
): List<WebDavCompletedRecord> {
    require(limit > 0)
    return (existing.filterNot { it.id == record.id } + record)
        .sortedBy { it.completedAt }
        .takeLast(limit)
}
