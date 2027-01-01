/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.chiller3.bcr.R
import com.chiller3.bcr.ui.AppScreen
import com.chiller3.bcr.ui.BetterSegmentedShapes
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceCategory
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.PreferenceDefaults
import com.chiller3.bcr.ui.betterSegmentedShapes
import com.chiller3.bcr.webdav.WebDavQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun TranscriptionTasksScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var resumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var items by remember { mutableStateOf<List<TaskItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(resumed, reloadKey) {
        if (!resumed) return@LaunchedEffect
        while (true) {
            val snapshot = withContext(Dispatchers.IO) {
                TranscriptionTasks.list(context)
            }
            items = snapshot
            now = System.currentTimeMillis()
            loaded = true
            delay(1_000)
        }
    }

    AppScreen(
        title = { Text(text = stringResource(R.string.transcription_tasks_title)) },
        onBack = onBack,
    ) { params ->
        val retryFailed = stringResource(R.string.transcription_tasks_retry_failed)
        TranscriptionTasksContent(
            items = items,
            loaded = loaded,
            now = now,
            onCancel = { item ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        TranscriptionJobService.cancelTask(context, item.task.id)
                    }
                    reloadKey++
                }
            },
            onRetry = { item ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        when (item.task.kind) {
                            TaskKind.LOCAL -> TranscriptionJobService.retryTask(context, item.task.id)
                            TaskKind.WEBDAV -> runCatching {
                                WebDavQueue(context).retry()
                            }.isSuccess
                        }
                    }
                    if (!ok) {
                        params.snackbarHostState.showSnackbar(retryFailed)
                    }
                    reloadKey++
                }
            },
            contentPadding = params.contentPadding,
        )
    }
}

@Composable
private fun TranscriptionTasksContent(
    items: List<TaskItem>,
    loaded: Boolean,
    now: Long,
    onCancel: (TaskItem) -> Unit,
    onRetry: (TaskItem) -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    PreferenceColumn(contentPadding = contentPadding) {
        val active = items.filter { it.task.isVisibleInActiveScreen }
        if (loaded && active.isEmpty()) {
            item(key = "empty") {
                Preference(
                    onClick = {},
                    shapes = BetterSegmentedShapes.single(),
                    colors = PreferenceDefaults.preferenceInfoColors(),
                    title = {
                        Text(text = stringResource(R.string.transcription_tasks_empty_title))
                    },
                    summary = {
                        Text(text = stringResource(R.string.transcription_tasks_empty_desc))
                    },
                )
            }
        } else if (loaded) {
            item(key = "active_header") {
                PreferenceCategory(
                    title = {
                        Text(text = stringResource(R.string.transcription_tasks_section_active))
                    },
                )
            }
            itemsIndexed(items = active, key = { _, item -> item.task.id }) { index, item ->
                TaskPreference(
                    item = item,
                    now = now,
                    shapes = betterSegmentedShapes(index, active.size),
                    onCancel = { onCancel(item) },
                    onRetry = { onRetry(item) },
                )
            }
        }
    }
}

@Composable
private fun TaskPreference(
    item: TaskItem,
    now: Long,
    shapes: ListItemShapes,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    val task = item.task
    val label = task.label?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.transcription_tasks_untitled)

    Preference(
        onClick = {},
        shapes = shapes,
        title = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        summary = {
            Column {
                val progress = computeTaskProgress(task, now)
                val status = taskStatusText(task.status)
                val kind = if (task.kind == TaskKind.LOCAL) {
                    stringResource(R.string.transcription_tasks_kind_local)
                } else {
                    stringResource(R.string.transcription_tasks_kind_webdav)
                }
                Text(
                    text = stringResource(R.string.transcription_tasks_status_line, status, kind),
                    style = MaterialTheme.typography.labelLarge,
                    color = when (task.status) {
                        TaskStatus.FAILED -> MaterialTheme.colorScheme.error
                        TaskStatus.RUNNING -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                val stage = taskStageText(task)
                if (stage != null) {
                    Text(
                        text = stage,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                if (task.status == TaskStatus.FAILED) {
                    Text(
                        text = taskErrorText(task.errorCode),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                if (task.isActive) {
                    val progressText = taskProgressText(task, progress)
                    if (progressText != null) {
                        Text(
                            text = progressText,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    val audioText = taskAudioText(progress)
                    if (audioText != null) {
                        Text(
                            text = audioText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    val fraction = progress.fraction
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                        )
                    } else if (task.status == TaskStatus.RUNNING) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                        )
                    }
                    Text(
                        text = taskMetaText(item, task, progress, now),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                if (item.canCancel || item.canRetry) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (item.canRetry) {
                            TextButton(onClick = onRetry) {
                                Text(text = stringResource(R.string.transcription_tasks_action_retry))
                            }
                        }
                        if (item.canCancel) {
                            TextButton(onClick = onCancel) {
                                Text(text = stringResource(R.string.transcription_tasks_action_cancel))
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun taskStatusText(status: TaskStatus): String = when (status) {
    TaskStatus.QUEUED -> stringResource(R.string.transcription_tasks_status_queued)
    TaskStatus.RUNNING -> stringResource(R.string.transcription_tasks_status_running)
    TaskStatus.COMPLETED -> stringResource(R.string.transcription_tasks_status_completed)
    TaskStatus.FAILED -> stringResource(R.string.transcription_tasks_status_failed)
    TaskStatus.CANCELLED -> stringResource(R.string.transcription_tasks_status_cancelled)
}

@Composable
private fun taskStageText(task: TranscriptionTask): String? {
    if (task.status != TaskStatus.QUEUED && task.status != TaskStatus.RUNNING) return null

    val base = when (task.stage) {
        TaskStage.QUEUED -> stringResource(R.string.transcription_tasks_stage_queued)
        TaskStage.WAITING_TRANSCRIPTION ->
            stringResource(R.string.transcription_tasks_stage_waiting_transcription)
        TaskStage.WAITING_UPLOAD ->
            stringResource(R.string.transcription_tasks_stage_waiting_upload)
        TaskStage.PREPARING -> stringResource(R.string.transcription_tasks_stage_preparing)
        TaskStage.DECODING_AUDIO -> stringResource(R.string.transcription_tasks_stage_decoding)
        TaskStage.LOADING_MODEL -> stringResource(R.string.transcription_tasks_stage_loading_model)
        TaskStage.TRANSCRIBING -> stringResource(R.string.transcription_tasks_stage_transcribing)
        TaskStage.WRITING_TRANSCRIPT -> stringResource(R.string.transcription_tasks_stage_writing)
        TaskStage.UPLOADING -> stringResource(R.string.transcription_tasks_stage_uploading)
        TaskStage.DONE -> stringResource(R.string.transcription_tasks_stage_done)
        null -> if (task.status == TaskStatus.QUEUED) {
            stringResource(R.string.transcription_tasks_stage_queued)
        } else {
            null
        }
    }

    val detail = when {
        task.stage == TaskStage.TRANSCRIBING && task.chunkIndex != null -> {
            val total = task.chunksTotal
            if (total != null && total > 0) {
                stringResource(
                    R.string.transcription_tasks_detail_chunk_of,
                    task.chunkIndex,
                    total,
                )
            } else {
                stringResource(R.string.transcription_tasks_detail_chunk, task.chunkIndex)
            }
        }
        task.stage == TaskStage.UPLOADING && task.fileIndex != null &&
            task.fileCount != null && task.fileCount > 0 ->
            stringResource(
                R.string.transcription_tasks_detail_file_of,
                task.fileIndex,
                task.fileCount,
            )
        else -> null
    }

    return when {
        base != null && detail != null -> "$base · $detail"
        base != null -> base
        else -> detail
    }
}

@Composable
private fun taskProgressText(task: TranscriptionTask, progress: TaskProgress): String? {
    val parts = ArrayList<String>()
    val percent = progress.percent
    if (percent != null) {
        parts.add(stringResource(R.string.transcription_tasks_detail_percent, percent))
    }
    val done = progress.chunksDone
    val total = progress.chunksTotal
    if (done != null) {
        parts.add(
            when {
                total != null -> stringResource(
                    R.string.transcription_tasks_detail_chunks_of,
                    done,
                    total,
                )
                task.status == TaskStatus.QUEUED -> stringResource(
                    R.string.transcription_tasks_detail_saved_chunks,
                    done,
                )
                else -> stringResource(R.string.transcription_tasks_detail_chunks, done)
            }
        )
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
private fun taskAudioText(progress: TaskProgress): String? {
    val processed = progress.processedDurationMs ?: return null
    val total = progress.totalDurationMs
    return if (total != null) {
        stringResource(
            R.string.transcription_tasks_detail_audio_of,
            formatDurationMs(processed),
            formatDurationMs(total),
        )
    } else {
        stringResource(
            R.string.transcription_tasks_detail_audio,
            formatDurationMs(processed),
        )
    }
}

@Composable
private fun taskMetaText(
    item: TaskItem,
    task: TranscriptionTask,
    progress: TaskProgress,
    now: Long,
): String {
    val elapsed = progress.elapsedMs
    if (task.status == TaskStatus.RUNNING && elapsed != null) {
        return stringResource(
            R.string.transcription_tasks_detail_elapsed,
            formatDurationMs(elapsed),
        )
    }
    val queuePosition = item.queuePosition
    val queueTotal = item.queueTotal
    if (task.status == TaskStatus.QUEUED && queuePosition != null && queueTotal != null) {
        return stringResource(
            R.string.transcription_tasks_detail_queue,
            queuePosition,
            queueTotal,
        )
    }
    return taskUpdatedText(task.updatedAt, now)
}

@Composable
private fun taskUpdatedText(updatedAt: Long, now: Long): String {
    val age = (now - updatedAt).coerceAtLeast(0L)
    return when {
        age < 5_000L -> stringResource(R.string.transcription_tasks_updated_now)
        age < 60_000L -> stringResource(
            R.string.transcription_tasks_updated_seconds,
            (age / 1_000L).toInt(),
        )
        age < 3_600_000L -> stringResource(
            R.string.transcription_tasks_updated_minutes,
            (age / 60_000L).toInt(),
        )
        age < 86_400_000L -> stringResource(
            R.string.transcription_tasks_updated_hours,
            (age / 3_600_000L).toInt(),
        )
        else -> stringResource(
            R.string.transcription_tasks_updated_days,
            (age / 86_400_000L).toInt(),
        )
    }
}

@Composable
private fun taskErrorText(code: String?): String = when {
    code == "model_missing" ->
        stringResource(R.string.transcription_tasks_error_model_missing)
    code == "audio" -> stringResource(R.string.transcription_tasks_error_audio)
    code == "audio_missing" ->
        stringResource(R.string.transcription_tasks_error_audio_missing)
    code == "output" -> stringResource(R.string.transcription_tasks_error_output)
    code == "permission" -> stringResource(R.string.transcription_tasks_error_permission)
    code == "engine" -> stringResource(R.string.transcription_tasks_error_engine)
    code == "scheduling" -> stringResource(R.string.transcription_tasks_error_scheduling)
    code == "interrupted" -> stringResource(R.string.transcription_tasks_error_interrupted)
    code == "storage" -> stringResource(R.string.transcription_tasks_error_storage)
    code == "transcription" ->
        stringResource(R.string.transcription_tasks_error_transcription)
    code == "verification" ->
        stringResource(R.string.transcription_tasks_error_webdav_verification)
    code == "tls" -> stringResource(R.string.transcription_tasks_error_webdav_tls)
    code == "local" -> stringResource(R.string.transcription_tasks_error_webdav_local)
    code != null && code.startsWith("http:") && code.length > "http:".length ->
        stringResource(R.string.transcription_tasks_error_webdav_http, code.removePrefix("http:"))
    code == "unknown" -> stringResource(R.string.transcription_tasks_error_unknown)
    else -> stringResource(R.string.transcription_tasks_error_unknown)
}
