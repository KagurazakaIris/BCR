/*
 * SPDX-FileCopyrightText: 2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.settings

import android.text.format.Formatter
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.chiller3.bcr.R
import com.chiller3.bcr.transcription.TranscriptionModel

@Composable
fun TranscriptionConsentDialog(
    onModelPage: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val downloadSize = remember(context) {
        Formatter.formatShortFileSize(context, TranscriptionModel.DOWNLOAD_SIZE_BYTES)
    }

    AlertDialog(
        title = { Text(text = stringResource(R.string.transcription_consent_title)) },
        text = {
            Column {
                Text(stringResource(R.string.transcription_consent_message, downloadSize))
                TextButton(onClick = onModelPage) {
                    Text(stringResource(R.string.transcription_model_page))
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(R.string.transcription_consent_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}
