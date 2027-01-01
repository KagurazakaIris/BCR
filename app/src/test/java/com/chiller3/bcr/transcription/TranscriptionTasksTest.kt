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
        id: String = "local:6",
        kind: TaskKind = TaskKind.LOCAL,
        jobId: Int? = 6,
        createdAt: Long = 100L,
        manual: Boolean = false,
        sourceUri: String? = "content://example/audio",
    ) = TranscriptionTask(
        id = id,
        kind = kind,
        status = status,
        stage = if (status == TaskStatus.FAILED) null else TaskStage.QUEUED,
        createdAt = createdAt,
        updatedAt = createdAt + 100L,
        startedAt = 150L,
        finishedAt = if (status == TaskStatus.QUEUED || status == TaskStatus.RUNNING) null else 300L,
        label = "call.m4a",
        errorCode = errorCode,
        chunksDone = chunksDone,
        chunksTotal = chunksTotal,
        chunkIndex = chunksDone,
        decodedSamples = 1234L,
        totalSamples = totalSamples,
        sourceUri = sourceUri,
        sourcePath = "Recordings/call.m4a",
        jobId = jobId,
        manual = manual,
    )

    @Test
    fun parseValidCheckpoint() {
        val parsed = parseLocalCheckpoint("""{"chunks":3,"text":"hello\nworld\n"}""")
        assertNotNull(parsed)
        assertEquals(3, parsed!!.chunks)
        assertEquals("hello\nworld\n", parsed.text)
        assertNull(parsed.modelKey)
    }

    @Test
    fun parseCheckpointWithModelKey() {
        val parsed = parseLocalCheckpoint(
            """{"chunks":2,"text":"hi\n","modelKey":"tinyasr:en","sourceUri":"content://example/audio","sourceSize":123,"sourceModified":456}""",
        )
        assertNotNull(parsed)
        assertEquals(2, parsed!!.chunks)
        assertEquals("tinyasr:en", parsed.modelKey)
        assertEquals("content://example/audio", parsed.sourceUri)
        assertEquals(123L, parsed.sourceSize)
        assertEquals(456L, parsed.sourceModified)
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

    @Test
    fun retryPreservesManualOrigin() {
        val failed = task(status = TaskStatus.FAILED, manual = true)
        val retried = retryLocalTask(failed, savedChunks = null, now = 400L)
        assertNotNull(retried)
        assertEquals(true, retried!!.manual)
    }

    @Test
    fun retryPreservesOverwrite() {
        val failed = task(status = TaskStatus.FAILED, manual = true).copy(overwrite = true)
        val retried = retryLocalTask(failed, savedChunks = null, now = 400L)
        assertNotNull(retried)
        assertEquals(true, retried!!.overwrite)
    }

    @Test
    fun scheduleFillsOnlyBoundedSlotsInOrder() {
        val tasks = (1..10).map { index ->
            task(
                status = TaskStatus.QUEUED,
                id = "local:$index",
                jobId = index,
                createdAt = index.toLong(),
            )
        }
        val selected = selectLocalTasksToSchedule(
            tasks = tasks,
            pendingLocalJobIds = emptySet(),
            maxSlots = 3,
            transcriptionEnabled = true,
        )
        assertEquals(listOf("local:1", "local:2", "local:3"), selected.map { it.id })
    }

    @Test
    fun scheduleCountsPendingJobsAndSkipsTasksAlreadyScheduled() {
        val tasks = (1..5).map { index ->
            task(
                status = TaskStatus.QUEUED,
                id = "local:$index",
                jobId = index,
                createdAt = index.toLong(),
            )
        }
        val selected = selectLocalTasksToSchedule(
            tasks = tasks,
            pendingLocalJobIds = setOf(2, 4),
            maxSlots = 4,
            transcriptionEnabled = true,
        )
        assertEquals(listOf("local:1", "local:3"), selected.map { it.id })
    }

    @Test
    fun scheduleBacklogBeyondSchedulerCapacity() {
        val count = MAX_PENDING_LOCAL_JOBS * 5
        val tasks = (1..count).map { index ->
            task(
                status = TaskStatus.QUEUED,
                id = "local:$index",
                jobId = index,
                createdAt = index.toLong(),
            )
        }
        val first = selectLocalTasksToSchedule(
            tasks = tasks,
            pendingLocalJobIds = emptySet(),
            maxSlots = MAX_PENDING_LOCAL_JOBS,
            transcriptionEnabled = true,
        )
        assertEquals(MAX_PENDING_LOCAL_JOBS, first.size)
        assertEquals("local:1", first.first().id)
        assertEquals("local:$MAX_PENDING_LOCAL_JOBS", first.last().id)

        val pending = first.mapNotNull { it.jobId }.toSet()
        val next = selectLocalTasksToSchedule(
            tasks = tasks,
            pendingLocalJobIds = pending,
            maxSlots = MAX_PENDING_LOCAL_JOBS,
            transcriptionEnabled = true,
        )
        assertEquals(emptyList<TranscriptionTask>(), next)
        val finishedJob = MAX_PENDING_LOCAL_JOBS
        val pendingAfterFinish = pending - setOf(finishedJob)
        val remainingTasks = tasks.map { task ->
            if (task.jobId == finishedJob) task.copy(status = TaskStatus.COMPLETED) else task
        }
        val replacement = selectLocalTasksToSchedule(
            tasks = remainingTasks,
            pendingLocalJobIds = pendingAfterFinish,
            maxSlots = MAX_PENDING_LOCAL_JOBS,
            transcriptionEnabled = true,
        )
        assertEquals(listOf("local:${MAX_PENDING_LOCAL_JOBS + 1}"), replacement.map { it.id })
    }

    @Test
    fun scheduleAllowsManualTasksWhenAutomaticPreferenceIsOff() {
        val automatic = task(
            status = TaskStatus.QUEUED,
            id = "local:1",
            jobId = 1,
            createdAt = 1L,
            manual = false,
        )
        val manual = task(
            status = TaskStatus.QUEUED,
            id = "local:2",
            jobId = 2,
            createdAt = 2L,
            manual = true,
        )
        val selected = selectLocalTasksToSchedule(
            tasks = listOf(automatic, manual),
            pendingLocalJobIds = emptySet(),
            maxSlots = 10,
            transcriptionEnabled = false,
        )
        assertEquals(listOf("local:2"), selected.map { it.id })
    }

    @Test
    fun scheduleIgnoresInactiveAndNonLocalTasks() {
        val tasks = listOf(
            task(status = TaskStatus.QUEUED, id = "local:1", jobId = 1),
            task(status = TaskStatus.RUNNING, id = "local:2", jobId = 2),
            task(status = TaskStatus.FAILED, id = "local:3", jobId = 3),
            task(status = TaskStatus.COMPLETED, id = "local:4", jobId = 4),
            task(status = TaskStatus.QUEUED, id = "webdav:entry", kind = TaskKind.WEBDAV, jobId = 5),
            task(status = TaskStatus.QUEUED, id = "local:6", jobId = null),
            task(status = TaskStatus.QUEUED, id = "local:7", jobId = 7, sourceUri = null),
        )
        val selected = selectLocalTasksToSchedule(
            tasks = tasks,
            pendingLocalJobIds = emptySet(),
            maxSlots = 10,
            transcriptionEnabled = true,
        )
        assertEquals(listOf("local:1"), selected.map { it.id })
    }

    @Test
    fun automaticDisableCancelSelectionPreservesManualTasks() {
        val manualQueued = task(status = TaskStatus.QUEUED, manual = true)
        val autoQueued = task(status = TaskStatus.QUEUED, manual = false)
        val autoFailed = task(status = TaskStatus.FAILED, manual = false)
        val webDav = task(status = TaskStatus.QUEUED, kind = TaskKind.WEBDAV, manual = false)
        assertEquals(false, shouldCancelOnAutomaticDisable(manualQueued))
        assertEquals(true, shouldCancelOnAutomaticDisable(autoQueued))
        assertEquals(false, shouldCancelOnAutomaticDisable(autoFailed))
        assertEquals(false, shouldCancelOnAutomaticDisable(webDav))
    }

    @Test
    fun oldTaskDefaultsToAutomaticOrigin() {
        val legacy = TranscriptionTask(
            id = "local:1",
            kind = TaskKind.LOCAL,
            status = TaskStatus.QUEUED,
            createdAt = 1L,
            updatedAt = 1L,
        )
        assertEquals(false, legacy.manual)
        assertEquals(false, legacy.overwrite)
        assertEquals(true, shouldCancelOnAutomaticDisable(legacy))
    }

    @Test
    fun activeScreenShowsOnlyTranscriptionWork() {
        val localQueued = task(status = TaskStatus.QUEUED).copy(stage = TaskStage.QUEUED)
        val localRunning = task(status = TaskStatus.RUNNING).copy(stage = TaskStage.TRANSCRIBING)
        val webDavTranscribing = task(
            status = TaskStatus.RUNNING,
            kind = TaskKind.WEBDAV,
        ).copy(stage = TaskStage.TRANSCRIBING)
        val webDavWaitingTranscription = task(
            status = TaskStatus.QUEUED,
            kind = TaskKind.WEBDAV,
        ).copy(stage = TaskStage.WAITING_TRANSCRIPTION)
        val webDavWaitingUpload = task(
            status = TaskStatus.QUEUED,
            kind = TaskKind.WEBDAV,
        ).copy(stage = TaskStage.WAITING_UPLOAD)
        val webDavUploading = task(
            status = TaskStatus.RUNNING,
            kind = TaskKind.WEBDAV,
        ).copy(stage = TaskStage.UPLOADING)
        val failed = task(status = TaskStatus.FAILED)
        val completed = task(status = TaskStatus.COMPLETED)

        assertEquals(true, localQueued.isVisibleInActiveScreen)
        assertEquals(true, localRunning.isVisibleInActiveScreen)
        assertEquals(true, webDavTranscribing.isVisibleInActiveScreen)
        assertEquals(true, webDavWaitingTranscription.isVisibleInActiveScreen)
        assertEquals(false, webDavWaitingUpload.isVisibleInActiveScreen)
        assertEquals(false, webDavUploading.isVisibleInActiveScreen)
        assertEquals(false, failed.isVisibleInActiveScreen)
        assertEquals(false, completed.isVisibleInActiveScreen)
    }
}
