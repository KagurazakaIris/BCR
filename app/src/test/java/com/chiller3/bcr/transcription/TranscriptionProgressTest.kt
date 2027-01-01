/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptionProgressTest {
    private fun task(
        id: String = "local:1",
        kind: TaskKind = TaskKind.LOCAL,
        status: TaskStatus = TaskStatus.RUNNING,
        stage: TaskStage? = TaskStage.TRANSCRIBING,
        jobId: Int? = 1,
        createdAt: Long = 100L,
        startedAt: Long? = 1_000L,
        chunksDone: Int? = null,
        chunksTotal: Int? = null,
        chunkIndex: Int? = null,
        decodedSamples: Long? = null,
        totalSamples: Long? = null,
        sourceUri: String? = "content://example/audio",
        manual: Boolean = false,
    ) = TranscriptionTask(
        id = id,
        kind = kind,
        status = status,
        stage = stage,
        createdAt = createdAt,
        updatedAt = createdAt,
        startedAt = startedAt,
        chunksDone = chunksDone,
        chunksTotal = chunksTotal,
        chunkIndex = chunkIndex,
        decodedSamples = decodedSamples,
        totalSamples = totalSamples,
        sourceUri = sourceUri,
        jobId = jobId,
        manual = manual,
    )

    @Test
    fun progressUsesCompletedTranscriptionChunks() {
        val progress = computeTaskProgress(
            task(
                chunksDone = 3,
                chunksTotal = 10,
                decodedSamples = 123_456L,
                totalSamples = 480_000L,
            ),
            now = 5_500L,
        )

        assertEquals(30, progress.percent)
        assertEquals(0.3f, progress.fraction!!, 0.001f)
        assertEquals(3, progress.chunksDone)
        assertEquals(10, progress.chunksTotal)
        assertEquals(4_500L, progress.elapsedMs)
        assertEquals(samplesToDurationMs(123_456L), progress.processedDurationMs)
        assertEquals(samplesToDurationMs(480_000L), progress.totalDurationMs)
    }

    @Test
    fun activeTaskNeverReportsOneHundredPercent() {
        val active = computeTaskProgress(
            task(chunksDone = 10, chunksTotal = 10),
            now = 2_000L,
        )
        assertEquals(99, active.percent)
        assertEquals(0.99f, active.fraction!!, 0f)

        val completed = computeTaskProgress(
            task(status = TaskStatus.COMPLETED, stage = TaskStage.DONE, chunksDone = 10, chunksTotal = 10),
            now = 2_000L,
        )
        assertEquals(100, completed.percent)
        assertEquals(1f, completed.fraction!!, 0f)
    }

    @Test
    fun decodedAudioProgressIsNotTranscriptionProgress() {
        val fullDecode = computeTaskProgress(
            task(
                stage = TaskStage.DECODING_AUDIO,
                chunksDone = 1,
                chunksTotal = 4,
                decodedSamples = 4L * RecordingPcm.CHUNK_SAMPLES,
                totalSamples = 4L * RecordingPcm.CHUNK_SAMPLES,
            ),
            now = 2_000L,
        )
        assertEquals(25, fullDecode.percent)
        assertEquals(0.25f, fullDecode.fraction!!, 0.001f)
        assertEquals(60_000L, fullDecode.processedDurationMs)
        assertEquals(60_000L, fullDecode.totalDurationMs)
    }

    @Test
    fun progressHandlesMissingTotalDuration() {
        val derived = computeTaskProgress(
            task(
                stage = TaskStage.DECODING_AUDIO,
                totalSamples = 320_000L,
                decodedSamples = 160_000L,
            ),
            now = 2_000L,
        )
        assertEquals(2, derived.chunksTotal)
        assertEquals(0, derived.chunksDone)
        assertEquals(0, derived.percent)
        assertEquals(10_000L, derived.processedDurationMs)
        assertEquals(20_000L, derived.totalDurationMs)

        val unknownTotal = computeTaskProgress(
            task(
                stage = TaskStage.DECODING_AUDIO,
                decodedSamples = 160_000L,
            ),
            now = 2_000L,
        )
        assertNull(unknownTotal.percent)
        assertNull(unknownTotal.fraction)
        assertNull(unknownTotal.chunksTotal)
        assertNull(unknownTotal.totalDurationMs)
        assertEquals(10_000L, unknownTotal.processedDurationMs)
    }

    @Test
    fun queuedTaskShowsSavedProgressWithoutElapsed() {
        val queued = computeTaskProgress(
            task(
                status = TaskStatus.QUEUED,
                stage = TaskStage.WAITING_TRANSCRIPTION,
                startedAt = null,
                chunksDone = 5,
                chunksTotal = 20,
            ),
            now = 5_000L,
        )
        assertEquals(25, queued.percent)
        assertEquals(0.25f, queued.fraction!!, 0.001f)
        assertNull(queued.elapsedMs)

        val unknownTotal = computeTaskProgress(
            task(
                status = TaskStatus.QUEUED,
                stage = TaskStage.QUEUED,
                startedAt = null,
                chunksDone = 5,
            ),
            now = 5_000L,
        )
        assertNull(unknownTotal.percent)
        assertEquals(5, unknownTotal.chunksDone)
        assertNull(unknownTotal.chunksTotal)
    }

    @Test
    fun durationFormatting() {
        assertEquals(1_000L, samplesToDurationMs(RecordingPcm.SAMPLE_RATE.toLong()))
        assertEquals(0L, samplesToDurationMs(-10L))
        assertEquals("0:00", formatDurationMs(0L))
        assertEquals("1:05", formatDurationMs(65_000L))
        assertEquals("1:01:01", formatDurationMs(3_661_000L))
    }

    @Test
    fun queuePositionsFollowPlannedLocalOrder() {
        val tasks = listOf(
            task(id = "local:a", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 1, createdAt = 300L, startedAt = null),
            task(id = "local:b", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 5, createdAt = 100L, startedAt = null),
            task(id = "local:c", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 2, createdAt = 100L, startedAt = null),
            task(id = "local:run", status = TaskStatus.RUNNING, jobId = 0, createdAt = 50L),
            task(id = "local:failed", status = TaskStatus.FAILED, jobId = 9, createdAt = 10L, startedAt = null),
            task(id = "webdav:w1", kind = TaskKind.WEBDAV, status = TaskStatus.QUEUED, stage = TaskStage.WAITING_TRANSCRIPTION, jobId = null, createdAt = 200L, startedAt = null),
        )

        val positions = computeQueuePositions(tasks)

        assertEquals(TaskQueuePosition(1, 3), positions["local:c"])
        assertEquals(TaskQueuePosition(2, 3), positions["local:b"])
        assertEquals(TaskQueuePosition(3, 3), positions["local:a"])
        assertEquals(TaskQueuePosition(1, 1), positions["webdav:w1"])
        assertNull(positions["local:run"])
        assertNull(positions["local:failed"])
    }

    @Test
    fun queuePositionsExcludeUnschedulableLocalTasks() {
        val tasks = listOf(
            task(id = "local:no-uri", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 1, createdAt = 1L, startedAt = null, sourceUri = null, manual = true),
            task(id = "local:no-job", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = null, createdAt = 2L, startedAt = null, manual = true),
            task(id = "local:first", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 20, createdAt = 20L, startedAt = null, manual = false),
            task(id = "local:auto", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 30, createdAt = 30L, startedAt = null, manual = false),
            task(id = "local:manual", status = TaskStatus.QUEUED, stage = TaskStage.QUEUED, jobId = 40, createdAt = 40L, startedAt = null, manual = true),
        )

        val enabled = computeQueuePositions(tasks)
        assertEquals(TaskQueuePosition(1, 3), enabled["local:first"])
        assertEquals(TaskQueuePosition(2, 3), enabled["local:auto"])
        assertEquals(TaskQueuePosition(3, 3), enabled["local:manual"])
        assertNull(enabled["local:no-uri"])
        assertNull(enabled["local:no-job"])

        val disabled = computeQueuePositions(tasks, transcriptionEnabled = false)
        assertEquals(TaskQueuePosition(1, 1), disabled["local:manual"])
        assertNull(disabled["local:first"])
        assertNull(disabled["local:auto"])
        assertNull(disabled["local:no-uri"])
        assertNull(disabled["local:no-job"])
    }

    @Test
    fun webDavQueuePositionsFollowEntryOrder() {
        val tasks = listOf(
            task(id = "webdav:w1", kind = TaskKind.WEBDAV, status = TaskStatus.QUEUED, stage = TaskStage.WAITING_TRANSCRIPTION, jobId = null, createdAt = 100L, startedAt = null),
            task(id = "webdav:w2", kind = TaskKind.WEBDAV, status = TaskStatus.QUEUED, stage = TaskStage.WAITING_TRANSCRIPTION, jobId = null, createdAt = 300L, startedAt = null),
            task(id = "webdav:w3", kind = TaskKind.WEBDAV, status = TaskStatus.QUEUED, stage = TaskStage.WAITING_TRANSCRIPTION, jobId = null, createdAt = 200L, startedAt = null),
            task(id = "webdav:upload", kind = TaskKind.WEBDAV, status = TaskStatus.QUEUED, stage = TaskStage.WAITING_UPLOAD, jobId = null, createdAt = 50L, startedAt = null),
        )

        val positions = computeQueuePositions(
            tasks,
            webDavOrder = listOf("webdav:w3", "webdav:w1", "webdav:w2"),
        )

        assertEquals(TaskQueuePosition(1, 3), positions["webdav:w3"])
        assertEquals(TaskQueuePosition(2, 3), positions["webdav:w1"])
        assertEquals(TaskQueuePosition(3, 3), positions["webdav:w2"])
        assertNull(positions["webdav:upload"])
    }
}
