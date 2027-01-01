/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.chiller3.bcr.ui.theme.AppTheme

class RecordingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            AppTheme {
                RecordingsScreen(onBack = ::finish)
            }
        }
    }
}
