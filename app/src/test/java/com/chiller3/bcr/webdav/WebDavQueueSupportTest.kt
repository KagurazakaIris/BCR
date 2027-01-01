// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class WebDavQueueSupportTest {
    @Test
    fun classifiesRetryableHttpFailure() {
        assertEquals(WebDavFailure("http:503", true),
            classifyWebDavFailure(WebDavClient.HttpFailure(503), localOperation = false))
        assertEquals(WebDavFailure("http:429", true),
            classifyWebDavFailure(WebDavClient.HttpFailure(429), localOperation = false))
        assertEquals(WebDavFailure("network", true),
            classifyWebDavFailure(WebDavClient.HttpFailure(-1), localOperation = false))
    }

    @Test
    fun classifiesPermanentFailuresWithoutLeakingMessages() {
        val password = "top-secret-password"
        val failures = listOf(
            WebDavClient.HttpFailure(403) to "http:403",
            WebDavClient.VerificationFailure() to "verification",
            SSLHandshakeException(password) to "tls",
            FileNotFoundException(password) to "local",
            IllegalStateException(password) to "local",
        )
        for ((error, reason) in failures) {
            val failure = classifyWebDavFailure(error, localOperation = false)
            assertEquals(reason, failure.reason)
            assertFalse(failure.retryable)
            assertFalse(failure.reason.contains(password))
        }
    }

    @Test
    fun classifiesTransientNetworkTimeoutAndLocalIo() {
        assertEquals(WebDavFailure("timeout", true),
            classifyWebDavFailure(SocketTimeoutException("secret"), localOperation = false))
        assertEquals(WebDavFailure("network", true),
            classifyWebDavFailure(IOException("https://user:secret@example.com"), localOperation = false))
        assertEquals(WebDavFailure("io", true),
            classifyWebDavFailure(IOException("secret"), localOperation = true))
    }

    @Test
    fun legacyRestorePathUsesFullLegacyPathWithoutExtension() {
        assertEquals(
            listOf("Recordings", "2026", "call"),
            legacyRestorePath("Recordings/2026/call.m4a", "call-123.m4a"),
        )
        assertEquals(
            listOf("call"),
            legacyRestorePath("call.ogg", "call-123.ogg"),
        )
    }

    @Test
    fun legacyRestorePathNullOrNullForMissingOrInvalidMetadataPath() {
        assertEquals(
            listOf("Recordings", "2026", "call"),
            legacyRestorePathOrNull("Recordings/2026/call.m4a"),
        )
        assertNull(legacyRestorePathOrNull(""))
        assertNull(legacyRestorePathOrNull("/absolute/call.m4a"))
        assertNull(legacyRestorePathOrNull("../call.m4a"))
        assertNull(legacyRestorePathOrNull("nested//call.m4a"))
        assertNull(legacyRestorePathOrNull("nested/.m4a"))
    }

    @Test
    fun legacyRestorePathFallsBackToAudioWhenPathInvalid() {
        assertEquals(listOf("call-123"), legacyRestorePath("", "call-123.m4a"))
        assertEquals(listOf("call-123"), legacyRestorePath("../escape.m4a", "call-123.m4a"))
        assertEquals(listOf("call-123"), legacyRestorePath("/absolute.m4a", "call-123.m4a"))
        val longName = "x".repeat(260) + ".m4a"
        assertEquals(listOf("call-123"), legacyRestorePath(longName, "call-123.m4a"))
    }

    @Test
    fun labelPrefersFullLocalFilenameOverTruncatedUploadName() {
        val fullName = "2026-01-01 12.34.56 very long caller name recording.m4a"
        assertEquals(
            fullName,
            webDavLabel("Recordings/$fullName", "truncated-name-uuid.m4a", "uuid"),
        )
        assertEquals(
            "call.m4a",
            webDavLabel(null, "call-uuid.m4a", "uuid"),
        )
        assertEquals(
            "call.m4a",
            webDavLabel("  ", "call-uuid.m4a", "uuid"),
        )
    }

    @Test
    fun completedHistoryIsBoundedDeduplicatedAndRecent() {
        val first = WebDavCompletedRecord("a", "a.m4a", 1L, 10L, 2)
        val second = WebDavCompletedRecord("b", "b.m4a", 2L, 20L, 2)
        val duplicate = WebDavCompletedRecord("a", "new-a.m4a", 1L, 30L, 2)
        val third = WebDavCompletedRecord("c", "c.m4a", 3L, 25L, 2)

        var history = addCompletedRecord(emptyList(), first, limit = 2)
        history = addCompletedRecord(history, second, limit = 2)
        assertEquals(listOf("a", "b"), history.map { it.id })

        history = addCompletedRecord(history, duplicate, limit = 2)
        assertEquals(listOf("b", "a"), history.map { it.id })
        assertEquals("new-a.m4a", history.last().label)

        history = addCompletedRecord(history, third, limit = 2)
        assertEquals(listOf("c", "a"), history.map { it.id })
        assertTrue(history.map { it.completedAt } == listOf(25L, 30L))
    }
}
