// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

internal class WebDavClient(
    private val directory: URI,
    username: String,
    password: String,
    private val connect: (URL) -> HttpURLConnection,
    private val checkActive: () -> Unit,
) {
    private val authorization = if (username.isEmpty()) {
        null
    } else {
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())
    }

    /**
     * Verify an existing upload before trying to create it. This is also the recovery path when
     * a previous PUT succeeded but its response was lost. An existing mismatch is never replaced.
     */
    fun archive(file: File, remoteName: String, mimeType: String) {
        require(remoteName.isNotEmpty() && '/' !in remoteName && remoteName !in listOf(".", ".."))
        val path = URI(null, null, "/$remoteName", null).toASCIIString().drop(1)
        val target = URI.create(directory.toASCIIString() + path).toURL()
        val size = file.length()
        val hash = file.inputStream().use { digest(it, size) }
            ?: throw IOException("Local file size changed")
        if (verify(target, size, hash)) {
            return
        }

        request(target, "PUT") { connection ->
            connection.doOutput = true
            connection.setRequestProperty("If-None-Match", "*")
            connection.setRequestProperty("Content-Type", mimeType)
            connection.setFixedLengthStreamingMode(size)
            try {
                connection.outputStream.use { output ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } catch (e: IOException) {
                // A server can reject a conditional PUT before it accepts the request body.
                val status = runCatching { connection.responseCode }.getOrDefault(-1)
                if (status !in 300..599) throw e
            }
            val status = connection.responseCode
            if (status !in 200..299 && status != HttpURLConnection.HTTP_PRECON_FAILED) {
                throw HttpFailure(status)
            }
        }

        if (!verify(target, size, hash)) {
            throw IOException("Uploaded file is not readable yet")
        }
    }

    private fun verify(target: URL, size: Long, hash: ByteArray): Boolean =
        request(target, "GET") { connection ->
            when (val status = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> false
                HttpURLConnection.HTTP_OK -> {
                    val encoding = connection.contentEncoding
                    if (connection.getHeaderField("Content-Range") != null ||
                        (encoding != null && !encoding.equals("identity", ignoreCase = true))) {
                        throw VerificationFailure()
                    }
                    val length = connection.contentLengthLong
                    if (length >= 0 && length != size) throw VerificationFailure()
                    val actual = connection.inputStream.use { digest(it, size) }
                    if (actual == null || !actual.contentEquals(hash)) throw VerificationFailure()
                    true
                }
                else -> throw HttpFailure(status)
            }
        }

    private fun digest(input: InputStream, expectedSize: Long): ByteArray? {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = expectedSize
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count == -1) break
            remaining -= count
            if (remaining < 0) return null
            hash.update(buffer, 0, count)
        }
        return if (remaining == 0L) hash.digest() else null
    }

    private inline fun <T> request(url: URL, method: String, block: (HttpURLConnection) -> T): T {
        checkActive()
        val connection = connect(url)
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Cache-Control", "no-cache, no-store")
            authorization?.let { connection.setRequestProperty("Authorization", it) }
            return block(connection)
        } finally {
            connection.disconnect()
        }
    }

    class HttpFailure(val status: Int) : IOException("HTTP $status") {
        val retryable: Boolean
            get() = status in listOf(-1, 408, 423, 425, 429) || status in 500..599
    }

    class VerificationFailure : IOException("The remote file does not match the local file")

    companion object {
        private const val BUFFER_SIZE = 64 * 1024

        fun directory(address: String): URI {
            val uri = URI.create(address.trim()).normalize()
            require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                    uri.port in -1..65535 && uri.port != 0)
            val authority = uri.rawAuthority.lowercase()
            val path = uri.rawPath.let { if (it.endsWith('/')) it else "$it/" }
            return URI.create(URI.create("https://$authority$path").toASCIIString())
        }
    }
}
