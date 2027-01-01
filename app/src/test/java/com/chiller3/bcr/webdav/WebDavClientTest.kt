// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

class WebDavClientTest {
    private data class RecordedRequest(
        val method: String,
        val rawPath: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.firstOrNull()
    }

    private data class Response(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(),
        val chunked: Boolean = false,
    )

    private class Fixture(
        pathPrefix: String = "/dav/",
        private val responder: (RecordedRequest) -> Response,
    ) : AutoCloseable {
        private val recorded = mutableListOf<RecordedRequest>()
        private val server = HttpServer.create(
            InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val directory: URI

        val requests: List<RecordedRequest>
            get() = synchronized(recorded) { recorded.toList() }

        init {
            server.createContext("/") { exchange -> handle(exchange) }
            server.start()
            directory = URI("http://127.0.0.1:${server.address.port}$pathPrefix")
        }

        private fun handle(exchange: HttpExchange) {
            try {
                val request = RecordedRequest(
                    method = exchange.requestMethod,
                    rawPath = exchange.requestURI.rawPath,
                    path = exchange.requestURI.path,
                    headers = exchange.requestHeaders.mapValues { it.value.toList() },
                    body = exchange.requestBody.use { it.readBytes() },
                )
                synchronized(recorded) { recorded.add(request) }

                val response = responder(request)
                response.headers.forEach { (name, value) ->
                    exchange.responseHeaders.add(name, value)
                }
                if (response.chunked) {
                    exchange.sendResponseHeaders(response.status, 0)
                } else {
                    val length = if (response.body.isEmpty()) -1L else response.body.size.toLong()
                    exchange.sendResponseHeaders(response.status, length)
                }
                if (response.body.isNotEmpty()) {
                    exchange.responseBody.use { it.write(response.body) }
                }
            } finally {
                exchange.close()
            }
        }

        override fun close() {
            server.stop(0)
        }
    }

    private val tempFiles = mutableListOf<File>()

    @After
    fun cleanUpTempFiles() {
        tempFiles.forEach { it.delete() }
    }

    private fun tempFile(content: ByteArray): File =
        File.createTempFile("webdav-test", ".bin").also {
            it.writeBytes(content)
            tempFiles.add(it)
        }

    private fun newClient(
        fixture: Fixture,
        username: String = "alice",
        password: String = "s3cr3t",
    ): WebDavClient = WebDavClient(
        directory = fixture.directory,
        username = username,
        password = password,
        connect = { url -> url.openConnection() as HttpURLConnection },
        checkActive = {},
    )

    private fun basicAuth(username: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())

    @Test
    fun testManualUploadVerifiesAndRemovesOnlyItsTestFile() {
        val stored = AtomicReference<ByteArray?>(null)

        Fixture { request ->
            when (request.method) {
                "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                "PUT" -> {
                    stored.set(request.body)
                    Response(201)
                }
                "DELETE" -> {
                    stored.set(null)
                    Response(204)
                }
                else -> Response(405)
            }
        }.use { fixture ->
            assertNull(newClient(fixture).testUpload())

            val requests = fixture.requests
            assertEquals(listOf("GET", "PUT", "GET", "DELETE"), requests.map { it.method })
            val path = requests.first().path
            assertTrue(path.startsWith("/dav/bcr-webdav-test-") && path.endsWith(".txt"))
            val auth = basicAuth("alice", "s3cr3t")
            assertTrue(requests.all { it.path == path && it.header("Authorization") == auth })
            assertEquals("*", requests[1].header("If-None-Match"))
            assertTrue(requests[1].body.isNotEmpty())
            assertNull(stored.get())
        }
    }

    @Test
    fun testManualUploadDoesNotRemoveAFileItDidNotCreate() {
        Fixture { request ->
            when (request.method) {
                "GET" -> Response(404)
                "PUT" -> Response(412)
                else -> Response(405)
            }
        }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).testUpload()
            }
            assertEquals(412, failure.status)
            assertEquals(listOf("GET", "PUT"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testManualUploadStillCleansUpAfterVerificationFails() {
        val uploaded = AtomicReference(false)
        Fixture { request ->
            when (request.method) {
                "GET" -> if (uploaded.get()) Response(200, byteArrayOf(0)) else Response(404)
                "PUT" -> {
                    uploaded.set(true)
                    Response(201)
                }
                "DELETE" -> Response(204)
                else -> Response(405)
            }
        }.use { fixture ->
            assertThrows(WebDavClient.VerificationFailure::class.java) {
                newClient(fixture).testUpload()
            }
            assertEquals(listOf("GET", "PUT", "GET", "DELETE"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testManualUploadReportsVerifiedFileWhenCleanupIsDenied() {
        val stored = AtomicReference<ByteArray?>(null)
        Fixture { request ->
            when (request.method) {
                "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                "PUT" -> {
                    stored.set(request.body)
                    Response(201)
                }
                "DELETE" -> Response(403)
                else -> Response(405)
            }
        }.use { fixture ->
            val failure = requireNotNull(newClient(fixture).testUpload())
            assertTrue(failure.verified)
            assertEquals(fixture.requests.last().path.substringAfterLast('/'), failure.filename)
            assertEquals(403, (failure.cause as WebDavClient.HttpFailure).status)
            assertEquals(listOf("GET", "PUT", "GET", "DELETE"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testManualUploadChecksWhetherDeleteTookEffectAfterServerError() {
        for (deleted in listOf(false, true)) {
            val stored = AtomicReference<ByteArray?>(null)

            Fixture { request ->
                when (request.method) {
                    "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                    "PUT" -> {
                        stored.set(request.body)
                        Response(201)
                    }
                    "DELETE" -> {
                        if (deleted) stored.set(null)
                        Response(500)
                    }
                    else -> Response(405)
                }
            }.use { fixture ->
                val warning = newClient(fixture).testUpload()
                if (deleted) {
                    assertNull(warning)
                } else {
                    val failure = requireNotNull(warning)
                    assertTrue(failure.verified)
                    assertEquals(fixture.requests.first().path.substringAfterLast('/'), failure.filename)
                    assertEquals(500, (failure.cause as WebDavClient.HttpFailure).status)
                }
                val requests = fixture.requests
                assertEquals(listOf("GET", "PUT", "GET", "DELETE", "GET"), requests.map { it.method })
                assertTrue(requests.all { it.path == requests.first().path })
            }
        }
    }

    @Test
    fun testUploadUsesOnlyGetPutOnFinalUrlAndVerifiesContent() {
        val payload = ByteArray(150_000) { (it * 31 % 251).toByte() }
        val file = tempFile(payload)
        val stored = AtomicReference<ByteArray?>(null)

        Fixture("/dav/sub/") { request ->
            when (request.method) {
                "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                "PUT" -> {
                    stored.set(request.body)
                    Response(201)
                }
                else -> Response(405)
            }
        }.use { fixture ->
            val progress = mutableListOf<Int?>()
            newClient(fixture).archive(file, "call recording 1.m4a", "audio/mp4") {
                progress.add(it)
            }

            assertEquals(listOf(null, 0, 43, 87, 100, null), progress)
            assertArrayEquals(payload, stored.get())
            val requests = fixture.requests
            assertEquals(listOf("GET", "PUT", "GET"), requests.map { it.method })

            val expectedRawPath = "/dav/sub/call%20recording%201.m4a"
            val expectedPath = "/dav/sub/call recording 1.m4a"
            assertTrue(requests.all { it.rawPath == expectedRawPath })
            assertTrue(requests.all { it.path == expectedPath })

            val auth = basicAuth("alice", "s3cr3t")
            for (request in requests) {
                assertEquals(auth, request.header("Authorization"))
                assertEquals("identity", request.header("Accept-Encoding"))
                assertEquals("no-cache, no-store", request.header("Cache-Control"))
            }

            val put = requests[1]
            assertEquals("*", put.header("If-None-Match"))
            assertEquals("audio/mp4", put.header("Content-Type"))
            assertEquals(payload.size.toString(), put.header("Content-Length"))
            assertArrayEquals(payload, put.body)
            assertNull(requests[0].header("If-None-Match"))
            assertNull(requests[2].header("If-None-Match"))
        }
    }

    @Test
    fun testPreExistingMatchingRemoteIsIdempotent() {
        val payload = "already uploaded".toByteArray()
        val file = tempFile(payload)

        Fixture { request ->
            if (request.method == "GET") {
                Response(200, payload, headers = mapOf("Content-Encoding" to "identity"))
            } else {
                Response(500)
            }
        }.use { fixture ->
            val progress = mutableListOf<Int?>()
            newClient(fixture).archive(file, "existing.bin", "application/octet-stream") {
                progress.add(it)
            }

            assertEquals(listOf<Int?>(null), progress)
            val requests = fixture.requests
            assertEquals(listOf("GET"), requests.map { it.method })
            assertEquals("/dav/existing.bin", requests[0].rawPath)
        }
    }

    @Test
    fun testEmptyUsernameOmitsAuthorizationHeader() {
        val payload = "already uploaded".toByteArray()
        val file = tempFile(payload)

        Fixture { _ -> Response(200, payload) }.use { fixture ->
            newClient(fixture, username = "", password = "ignored")
                .archive(file, "existing.bin", "application/octet-stream")

            val requests = fixture.requests
            assertEquals(listOf("GET"), requests.map { it.method })
            assertNull(requests[0].header("Authorization"))
        }
    }

    @Test
    fun testWrongRemoteBytesSameSizeAreNotReplacedOrDeleted() {
        val payload = ByteArray(4096) { it.toByte() }
        val conflicting = payload.copyOf().also { it[123] = (it[123] + 1).toByte() }
        val file = tempFile(payload)

        Fixture { request ->
            when (request.method) {
                "GET" -> Response(200, conflicting)
                "PUT" -> Response(500)
                "DELETE" -> Response(500)
                else -> Response(405)
            }
        }.use { fixture ->
            assertThrows(WebDavClient.VerificationFailure::class.java) {
                newClient(fixture).archive(file, "conflict.bin", "application/octet-stream")
            }

            val requests = fixture.requests
            assertEquals(listOf("GET"), requests.map { it.method })
            assertTrue(requests.none { it.method == "PUT" || it.method == "DELETE" })
        }
    }

    @Test
    fun testConditionalPutPreconditionFailedWithMatchingRemoteRecovers() {
        val payload = "uploaded by a racing client".toByteArray()
        val file = tempFile(payload)
        val stored = AtomicReference<ByteArray?>(null)

        Fixture { request ->
            when (request.method) {
                "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                "PUT" -> {
                    stored.set(payload)
                    Response(412)
                }
                else -> Response(405)
            }
        }.use { fixture ->
            newClient(fixture).archive(file, "race.bin", "application/octet-stream")

            assertArrayEquals(payload, stored.get())
            val requests = fixture.requests
            assertEquals(listOf("GET", "PUT", "GET"), requests.map { it.method })
            assertEquals("*", requests[1].header("If-None-Match"))
            assertArrayEquals(payload, requests[1].body)
        }
    }

    @Test
    fun testConditionalPutConflictWithDifferentRemoteFailsVerification() {
        val payload = "local payload".toByteArray()
        val conflicting = "other payload".toByteArray() // same size as local payload
        assertEquals(payload.size, conflicting.size)
        val file = tempFile(payload)
        val stored = AtomicReference<ByteArray?>(null)

        Fixture { request ->
            when (request.method) {
                "GET" -> stored.get()?.let { Response(200, it) } ?: Response(404)
                "PUT" -> {
                    stored.set(conflicting)
                    Response(412)
                }
                else -> Response(405)
            }
        }.use { fixture ->
            assertThrows(WebDavClient.VerificationFailure::class.java) {
                newClient(fixture).archive(file, "race.bin", "application/octet-stream")
            }

            val requests = fixture.requests
            assertEquals(listOf("GET", "PUT", "GET"), requests.map { it.method })
            assertTrue(requests.none { it.method == "DELETE" })
        }
    }

    @Test
    fun testHttpFailureRetryableClassification() {
        val retryable = listOf(-1, 408, 423, 425, 429, 500, 502, 503, 599)
        for (status in retryable) {
            val failure = WebDavClient.HttpFailure(status)
            assertEquals(status, failure.status)
            assertEquals("HTTP $status", failure.message)
            assertTrue("status $status should be retryable", failure.retryable)
        }

        val nonRetryable = listOf(0, 200, 204, 299, 300, 302, 400, 401, 403, 404,
            409, 412, 422, 424, 499, 600)
        for (status in nonRetryable) {
            assertFalse("status $status should not be retryable",
                WebDavClient.HttpFailure(status).retryable)
        }
    }

    @Test
    fun testRetryablePutFailurePropagatesWithoutFinalVerification() {
        val payload = "retry me".toByteArray()
        val file = tempFile(payload)

        Fixture { request ->
            if (request.method == "GET") Response(404) else Response(503)
        }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).archive(file, "retry.bin", "application/octet-stream")
            }
            assertEquals(503, failure.status)
            assertTrue(failure.retryable)
            assertEquals(listOf("GET", "PUT"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testRetryableGetFailurePropagates() {
        val payload = "retry me".toByteArray()
        val file = tempFile(payload)

        Fixture { Response(429) }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).archive(file, "retry.bin", "application/octet-stream")
            }
            assertEquals(429, failure.status)
            assertTrue(failure.retryable)
            assertEquals(listOf("GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testNonRetryableHttpFailurePropagates() {
        val payload = "denied".toByteArray()
        val file = tempFile(payload)

        Fixture { Response(403) }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).archive(file, "denied.bin", "application/octet-stream")
            }
            assertEquals(403, failure.status)
            assertFalse(failure.retryable)
            assertEquals(listOf("GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testUploadNotReadableAfterPutFails() {
        val payload = "not yet visible".toByteArray()
        val file = tempFile(payload)

        Fixture { request ->
            when (request.method) {
                "GET" -> Response(404)
                "PUT" -> Response(204)
                else -> Response(405)
            }
        }.use { fixture ->
            val failure = assertThrows(IOException::class.java) {
                newClient(fixture).archive(file, "late.bin", "application/octet-stream")
            }
            assertFalse(failure is WebDavClient.HttpFailure)
            assertFalse(failure is WebDavClient.VerificationFailure)
            assertEquals("Uploaded file is not readable yet", failure.message)
            assertEquals(listOf("GET", "PUT", "GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testRejectsVerificationWithContentRange() {
        val payload = "partial".toByteArray()
        val file = tempFile(payload)

        Fixture {
            Response(200, payload,
                headers = mapOf("Content-Range" to "bytes 0-${payload.size - 1}/${payload.size}"))
        }.use { fixture ->
            assertThrows(WebDavClient.VerificationFailure::class.java) {
                newClient(fixture).archive(file, "partial.bin", "application/octet-stream")
            }
            assertEquals(listOf("GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testRejectsVerificationWithContentEncoding() {
        val payload = "encoded".toByteArray()
        val file = tempFile(payload)

        Fixture {
            Response(200, payload, headers = mapOf("Content-Encoding" to "gzip"))
        }.use { fixture ->
            assertThrows(WebDavClient.VerificationFailure::class.java) {
                newClient(fixture).archive(file, "encoded.bin", "application/octet-stream")
            }
            assertEquals(listOf("GET"), fixture.requests.map { it.method })
        }
    }

    @Test
    fun testRejectsVerificationWithWrongContentLength() {
        val payload = ByteArray(128) { it.toByte() }
        val file = tempFile(payload)
        val bodies = listOf(
            payload.copyOf(payload.size - 1),
            payload + 1.toByte(),
        )

        for (body in bodies) {
            Fixture { Response(200, body) }.use { fixture ->
                assertThrows(WebDavClient.VerificationFailure::class.java) {
                    newClient(fixture).archive(file, "length.bin", "application/octet-stream")
                }
                assertEquals(listOf("GET"), fixture.requests.map { it.method })
            }
        }
    }

    @Test
    fun testRejectsTruncatedOrOversizedChunkedVerification() {
        val payload = ByteArray(4096) { (it * 7 % 251).toByte() }
        val file = tempFile(payload)
        val bodies = listOf(
            payload.copyOf(payload.size / 2),
            payload + byteArrayOf(1),
        )

        for (body in bodies) {
            Fixture { Response(200, body, chunked = true) }.use { fixture ->
                assertThrows(WebDavClient.VerificationFailure::class.java) {
                    newClient(fixture).archive(file, "chunked.bin", "application/octet-stream")
                }
                assertEquals(listOf("GET"), fixture.requests.map { it.method })
            }
        }
    }

    @Test
    fun testDoesNotFollowGetRedirect() {
        val payload = "redirected".toByteArray()
        val file = tempFile(payload)

        Fixture { request ->
            if (request.rawPath == "/dav/redirected.bin") {
                Response(200, payload)
            } else {
                Response(302, headers = mapOf("Location" to "/dav/redirected.bin"))
            }
        }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).archive(file, "target.bin", "application/octet-stream")
            }
            assertEquals(302, failure.status)
            assertFalse(failure.retryable)

            val requests = fixture.requests
            assertEquals(listOf("GET"), requests.map { it.method })
            assertEquals(listOf("/dav/target.bin"), requests.map { it.rawPath })
        }
    }

    @Test
    fun testDoesNotFollowPutRedirect() {
        val payload = "redirected".toByteArray()
        val file = tempFile(payload)

        Fixture { request ->
            when (request.rawPath) {
                "/dav/redirected.bin" -> Response(200, payload)
                else -> when (request.method) {
                    "GET" -> Response(404)
                    "PUT" -> Response(307, headers = mapOf("Location" to "/dav/redirected.bin"))
                    else -> Response(405)
                }
            }
        }.use { fixture ->
            val failure = assertThrows(WebDavClient.HttpFailure::class.java) {
                newClient(fixture).archive(file, "target.bin", "application/octet-stream")
            }
            assertEquals(307, failure.status)
            assertFalse(failure.retryable)

            val requests = fixture.requests
            assertEquals(listOf("GET", "PUT"), requests.map { it.method })
            assertEquals(listOf("/dav/target.bin", "/dav/target.bin"),
                requests.map { it.rawPath })
        }
    }

    @Test
    fun testRejectsInvalidRemoteNamesWithoutNetwork() {
        val file = tempFile("content".toByteArray())

        Fixture { Response(500) }.use { fixture ->
            val client = newClient(fixture)
            for (name in listOf("", ".", "..", "/absolute", "nested/file")) {
                assertThrows(IllegalArgumentException::class.java) {
                    client.archive(file, name, "application/octet-stream")
                }
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun testDirectoryNormalization() {
        assertEquals("https://example.com/dav/",
            WebDavClient.directory(" https://example.com/a/../dav ").toString())
        assertEquals("https://example.com/",
            WebDavClient.directory("https://example.com").toString())
        assertEquals("https://example.com:8443/dav/",
            WebDavClient.directory("HTTPS://EXAMPLE.COM:8443/dav/").toString())
    }

    @Test
    fun testDirectoryRejectsInvalidAddresses() {
        val invalid = listOf(
            "http://example.com/dav",
            "https://user@example.com/dav",
            "https://example.com/dav?query=1",
            "https://example.com/dav#fragment",
            "https://example.com:0/dav",
            "https://example.com:65536/dav",
            "https:///dav",
            "not a uri",
        )
        for (address in invalid) {
            assertThrows(address, IllegalArgumentException::class.java) {
                WebDavClient.directory(address)
            }
        }
    }
}
