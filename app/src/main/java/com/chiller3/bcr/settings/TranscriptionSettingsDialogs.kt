/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.settings

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.chiller3.bcr.R
import com.chiller3.bcr.transcription.QwenAsr
import com.chiller3.bcr.transcription.TinyAsrModels
import com.chiller3.bcr.transcription.TranscriptionEngine
import com.chiller3.bcr.transcription.TranscriptionModel
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.betterSegmentedShapes

@Composable
fun TranscriptionModelDialog(
    current: TranscriptionEngine,
    qwenSupported: Boolean,
    tinyAsrSupported: Boolean,
    onSelect: (TranscriptionEngine) -> Unit,
    onDismiss: () -> Unit,
) {
    val choices = listOf(
        Triple(
            TranscriptionEngine.QWEN,
            stringResource(R.string.transcription_model_name_qwen),
            stringResource(R.string.pref_transcription_model_qwen_desc),
        ) to qwenSupported,
        Triple(
            TranscriptionEngine.TINYASR,
            stringResource(R.string.transcription_model_name_tinyasr),
            stringResource(R.string.pref_transcription_model_tinyasr_desc),
        ) to tinyAsrSupported,
    )
    AlertDialog(
        title = { Text(text = stringResource(R.string.pref_transcription_model_name)) },
        text = {
            PreferenceColumn(fillScreen = false) {
                itemsIndexed(choices) { index, (choice, supported) ->
                    val (engine, name, description) = choice
                    Preference(
                        onClick = { onSelect(engine) },
                        shapes = betterSegmentedShapes(index = index, count = choices.size),
                        enabled = supported,
                        title = { Text(text = name) },
                        summary = {
                            Text(
                                text = if (supported) {
                                    description
                                } else {
                                    stringResource(R.string.pref_transcription_unsupported)
                                },
                            )
                        },
                    )
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
fun QwenLanguageDialog(
    current: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val autoLabel = stringResource(R.string.transcription_language_auto)
    val selectedLabel = stringResource(R.string.transcription_language_selected)
    val options = remember(current, autoLabel) {
        listOf<Pair<String?, String>>(null to autoLabel) +
            QwenAsr.supportedLanguages()
                .filter { it != current }
                .map { it to QwenAsr.displayName(it) }
                .let { list ->
                    if (current != null) {
                        listOf(current to QwenAsr.displayName(current)) + list
                    } else {
                        list
                    }
                }
    }

    AlertDialog(
        title = { Text(text = stringResource(R.string.pref_transcription_language_name)) },
        text = {
            PreferenceColumn(
                fillScreen = false,
                modifier = Modifier.heightIn(max = 420.dp),
            ) {
                itemsIndexed(options) { index, (language, label) ->
                    Preference(
                        onClick = { onSelect(language) },
                        shapes = betterSegmentedShapes(index = index, count = options.size),
                        title = { Text(text = label) },
                        summary = if (language == current) {
                            { Text(text = selectedLabel) }
                        } else {
                            null
                        },
                    )
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
fun TinyAsrLanguageDialog(
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val selectedLabel = stringResource(R.string.transcription_language_selected)
    val downloadedLabel = stringResource(R.string.transcription_language_downloaded)
    val installedPacks = remember(context) {
        TinyAsrModels.packs
            .filter { pack ->
                pack.languages.firstOrNull()?.let { code ->
                    TranscriptionModel.isReady(context, TranscriptionEngine.TINYASR, code)
                } == true
            }
            .mapTo(HashSet()) { it.id }
    }
    val languages = remember { TinyAsrModels.languages }

    AlertDialog(
        title = { Text(text = stringResource(R.string.pref_transcription_language_name)) },
        text = {
            PreferenceColumn(
                fillScreen = false,
                modifier = Modifier.heightIn(max = 420.dp),
            ) {
                itemsIndexed(languages) { index, code ->
                    val installed = TinyAsrModels.packForLanguage(code)?.let { it.id in installedPacks } == true
                    val selected = code == current
                    val status = listOfNotNull(
                        selectedLabel.takeIf { selected },
                        downloadedLabel.takeIf { installed },
                    ).joinToString(" · ")
                    Preference(
                        onClick = { onSelect(code) },
                        shapes = betterSegmentedShapes(index = index, count = languages.size),
                        title = { Text(text = TinyAsrModels.displayName(code)) },
                        summary = if (status.isNotEmpty()) {
                            { Text(text = status) }
                        } else {
                            null
                        },
                    )
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}
