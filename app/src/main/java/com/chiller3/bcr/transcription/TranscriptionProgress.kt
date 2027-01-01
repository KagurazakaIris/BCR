/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import java.util.Locale

internal data class TaskProgress(
    val percent: Int? = null,
    val fraction: Float? = null,
    val chunksDone: Int? = null,
    val chunksTotal: Int? = null,
    val processedDurationMs: Long? = null,
    val totalDurationMs: Long? = null,
    val elapsedMs: Long? = null,
)

internal data class TaskQueuePosition(
    val position: Int,
    val total: Int,
)

internal fun samplesToDurationMs(samples: Long): Long {
    if (samples <= 0L) return 0L
    return samples * 1_000L / RecordingPcm.SAMPLE_RATE
}

internal fun formatDurationMs(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }
}

/**
 * Real chunk-based progress. Decoded audio progress is reported separately and is never used as
 * a replacement for completed transcription chunks. Active tasks are capped below 100% because
 * saving the transcript is still work after the final chunk has been transcribed.
 */
internal fun computeTaskProgress(task: TranscriptionTask, now: Long): TaskProgress {
    val totalChunks = task.chunksTotal?.takeIf { it > 0 }
        ?: RecordingPcm.chunkCount(task.totalSamples)
    val rawDone = task.chunksDone
    val done = when {
        totalChunks != null && task.status == TaskStatus.COMPLETED -> totalChunks
        rawDone != null -> rawDone
        totalChunks != null && task.isActive -> 0
        else -> null
    }
    val clampedDone = done?.let { value ->
        if (totalChunks != null) value.coerceIn(0, totalChunks) else value.coerceAtLeast(0)
    }
    val percent = if (totalChunks != null && clampedDone != null && totalChunks > 0) {
        if (task.status == TaskStatus.COMPLETED) {
            100
        } else {
            ((clampedDone.toLong() * 100L) / totalChunks).toInt().coerceIn(0, 99)
        }
    } else {
        null
    }
    val fraction = if (totalChunks != null && clampedDone != null && totalChunks > 0) {
        if (task.status == TaskStatus.COMPLETED) {
            1f
        } else {
            (clampedDone.toFloat() / totalChunks.toFloat()).coerceIn(0f, 0.99f)
        }
    } else {
        null
    }
    // Only a completed task may present 100%, even if all chunks were transcribed while the
    // transcript is still being published.

    val totalSamples = task.totalSamples?.takeIf { it > 0L }
    val processedSamples = task.decodedSamples?.let { decoded ->
        if (totalSamples != null) {
            decoded.coerceIn(0L, totalSamples)
        } else {
            decoded.coerceAtLeast(0L)
        }
    }
    val elapsedMs = if (task.status == TaskStatus.RUNNING) {
        task.startedAt?.let { startedAt -> (now - startedAt).coerceAtLeast(0L) }
    } else {
        null
    }
    return TaskProgress(
        percent = percent,
        fraction = fraction,
        chunksDone = clampedDone,
        chunksTotal = totalChunks,
        processedDurationMs = processedSamples?.let(::samplesToDurationMs),
        totalDurationMs = totalSamples?.let(::samplesToDurationMs),
        elapsedMs = elapsedMs,
    )
}

/**
 * Planned waiting order within the same task kind. Local tasks follow the same order and
 * schedulability rules as [selectLocalTasksToSchedule]. WebDAV tasks follow the queue's entry
 * order when supplied. Running tasks are not part of the waiting list. JobScheduler does not
 * guarantee FIFO execution, so callers present this as a waiting queue position, not a promise.
 */
internal fun computeQueuePositions(
    tasks: List<TranscriptionTask>,
    webDavOrder: List<String> = emptyList(),
    transcriptionEnabled: Boolean = true,
): Map<String, TaskQueuePosition> {
    val positions = mutableMapOf<String, TaskQueuePosition>()
    val webDavIndex = webDavOrder.withIndex().associate { (index, id) -> id to index }
    for (kind in TaskKind.values()) {
        val waiting = tasks.filter { task ->
            task.kind == kind &&
                task.status == TaskStatus.QUEUED &&
                task.isVisibleInActiveScreen &&
                (kind != TaskKind.LOCAL || (
                    task.sourceUri != null &&
                        task.jobId != null &&
                        (task.manual || transcriptionEnabled)
                    ))
        }
        val ordered = when (kind) {
            TaskKind.LOCAL -> waiting.sortedWith(compareBy(
                { it.createdAt },
                { it.jobId ?: Int.MAX_VALUE },
                { it.id },
            ))
            TaskKind.WEBDAV -> waiting.sortedWith(compareBy(
                { webDavIndex[it.id] ?: Int.MAX_VALUE },
                { it.createdAt },
                { it.id },
            ))
        }
        ordered.forEachIndexed { index, task ->
            positions[task.id] = TaskQueuePosition(index + 1, ordered.size)
        }
    }
    return positions
}
