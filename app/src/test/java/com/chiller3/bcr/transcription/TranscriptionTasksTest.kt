/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptionTasksTest {
    private fun task(
        status: TaskStatus,
        chunksDone: Int? = null,
        chunksTotal: Int? = null,
        totalSamples: Long? = null,
        errorCode: String? = null,
    ) = TranscriptionTask(
        id = "local:6",
        kind = TaskKind.LOCAL,
        status = status,
        stage = if (status == TaskStatus.FAILED) null else TaskStage.QUEUED,
        createdAt = 100L,
        updatedAt = 200L,
        startedAt = 150L,
        finishedAt = if (status == TaskStatus.QUEUED || status == TaskStatus.RUNNING) null else 300L,
        label = "call.m4a",
        errorCode = errorCode,
        chunksDone = chunksDone,
        chunksTotal = chunksTotal,
        chunkIndex = chunksDone,
        decodedSamples = 1234L,
        totalSamples = totalSamples,
        sourceUri = "content://example/audio",
        sourcePath = "Recordings/call.m4a",
        jobId = 6,
    )

    @Test
    fun parseValidCheckpoint() {
        val parsed = parseLocalCheckpoint("""{"chunks":3,"text":"hello\nworld\n"}""")
        assertNotNull(parsed)
        assertEquals(3, parsed!!.chunks)
        assertEquals("hello\nworld\n", parsed.text)
    }

    @Test
    fun rejectCorruptCheckpoint() {
        assertNull(parseLocalCheckpoint(""))
        assertNull(parseLocalCheckpoint("{"))
        assertNull(parseLocalCheckpoint("[]"))
        assertNull(parseLocalCheckpoint("null"))
        assertNull(parseLocalCheckpoint("""{"chunks":1}"""))
        assertNull(parseLocalCheckpoint("""{"chunks":-1,"text":""}"""))
        assertNull(parseLocalCheckpoint("""{"chunks":"one","text":""}"""))
        assertNull(parseLocalCheckpoint("""{"chunks":1,"text":42}"""))
    }

    @Test
    fun retryFailedPreservesSavedProgress() {
        val failed = task(
            status = TaskStatus.FAILED,
            chunksDone = 4,
            chunksTotal = 10,
            totalSamples = 240_000L,
            errorCode = "audio",
        )

        val retried = retryLocalTask(failed, savedChunks = 5, now = 400L)

        assertNotNull(retried)
        assertEquals(TaskStatus.QUEUED, retried!!.status)
        assertEquals(TaskStage.QUEUED, retried.stage)
        assertNull(retried.errorCode)
        assertNull(retried.startedAt)
        assertNull(retried.finishedAt)
        assertEquals(5, retried.chunksDone)
        assertEquals(10, retried.chunksTotal)
        assertEquals(240_000L, retried.totalSamples)
        assertNull(retried.chunkIndex)
        assertNull(retried.decodedSamples)
        assertEquals(400L, retried.updatedAt)
        assertEquals("content://example/audio", retried.sourceUri)
        assertEquals("Recordings/call.m4a", retried.sourcePath)
        assertEquals(6, retried.jobId)
    }

    @Test
    fun retryFailedFillsSavedChunksFromCheckpoint() {
        val failed = task(status = TaskStatus.FAILED, chunksDone = null, chunksTotal = 7)
        val retried = retryLocalTask(failed, savedChunks = 3, now = 400L)
        assertNotNull(retried)
        assertEquals(3, retried!!.chunksDone)
        assertEquals(7, retried.chunksTotal)
    }

    @Test
    fun retryCancelledClearsProgress() {
        val cancelled = task(
            status = TaskStatus.CANCELLED,
            chunksDone = 3,
            chunksTotal = 8,
            totalSamples = 160_000L,
        )
        val retried = retryLocalTask(cancelled, savedChunks = 3, now = 400L)
        assertNotNull(retried)
        assertEquals(TaskStatus.QUEUED, retried!!.status)
        assertNull(retried.chunksDone)
        assertNull(retried.chunksTotal)
        assertNull(retried.totalSamples)
    }

    @Test
    fun retryIgnoresActiveAndCompletedTasks() {
        for (status in listOf(
            TaskStatus.QUEUED,
            TaskStatus.RUNNING,
            TaskStatus.COMPLETED,
        )) {
            assertNull(retryLocalTask(task(status = status), savedChunks = 1, now = 400L))
        }
    }
}
