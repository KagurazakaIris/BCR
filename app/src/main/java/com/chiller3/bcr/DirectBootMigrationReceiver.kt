/*
 * SPDX-FileCopyrightText: 2024 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.chiller3.bcr.transcription.TranscriptionJobService
import com.chiller3.bcr.webdav.WebDavQueue

class DirectBootMigrationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        WebDavQueue(context).recoverAfterStartup()
        TranscriptionJobService.requestLocalQueue(context)
        context.startService(Intent(context, DirectBootMigrationService::class.java))
    }
}
