/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.settings

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.extension.DOCUMENTSUI_AUTHORITY
import com.chiller3.bcr.extension.formattedString
import com.chiller3.bcr.output.DaysRetention
import com.chiller3.bcr.output.OutputFilenameGenerator
import com.chiller3.bcr.output.Retention
import com.chiller3.bcr.template.Template
import com.chiller3.bcr.template.templateSyntaxColors
import com.chiller3.bcr.ui.AppScreen
import com.chiller3.bcr.ui.BetterSegmentedShapes
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceCategory
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.SwitchPreference
import com.chiller3.bcr.ui.theme.AppTheme
import com.chiller3.bcr.webdav.WebDavQueue
import com.chiller3.bcr.webdav.WebDavSettings
import com.chiller3.bcr.webdav.WebDavUploadsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun OutputDirectoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Preferences(context) }
    val coroutineScope = rememberCoroutineScope()
    val webDavSaveFailed = stringResource(R.string.webdav_save_failed)
    val snackbarHostState = remember { SnackbarHostState() }

    var reloadPrefs by remember { mutableIntStateOf(0) }
    var outputDir by remember(reloadPrefs) { mutableStateOf(prefs.outputDirOrDefault) }
    var template by remember(reloadPrefs) {
        mutableStateOf(prefs.filenameTemplate ?: Preferences.DEFAULT_FILENAME_TEMPLATE)
    }
    var retention by remember(reloadPrefs) { mutableStateOf(Retention.fromPreferences(prefs)) }

    val webDavQueue = remember(context) { WebDavQueue(context.applicationContext) }
    var webDavSettings by remember { mutableStateOf<WebDavSettings?>(null) }
    var webDavLoaded by remember { mutableStateOf(false) }
    var webDavSaving by remember { mutableStateOf(false) }

    suspend fun saveWebDavSettings(
        enabled: Boolean,
        address: String,
        username: String,
        password: String,
    ): Boolean {
        if (webDavSaving) return false
        webDavSaving = true
        try {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    webDavQueue.saveSettings(enabled, address, username, password)
                    webDavQueue.readSettings()
                }
            }
            result.onSuccess { webDavSettings = it }
            if (result.isFailure) {
                coroutineScope.launch { snackbarHostState.showSnackbar(webDavSaveFailed) }
            }
            return result.isSuccess
        } finally {
            webDavSaving = false
        }
    }

    LaunchedEffect(webDavQueue) {
        webDavSettings = withContext(Dispatchers.IO) {
            runCatching { webDavQueue.readSettings() }.getOrNull()
        }
        webDavLoaded = true
    }

    val requestSafOutputDir = rememberLauncherForActivityResult(OpenPersistentDocumentTree()) { uri ->
        uri?.let {
            prefs.outputDir = it
            outputDir = it
        }
    }

    AppScreen(
        title = { Text(text = stringResource(R.string.pref_output_dir_name)) },
        onBack = onBack,
        onReset = {
            prefs.outputDir = null
            prefs.outputRetention = null
            reloadPrefs++
        },
        resetLabel = stringResource(R.string.pref_reset_local_storage),
        snackbarHostState = snackbarHostState,
    ) { params ->
        OutputDirectoryContent(
            outputDir = outputDir,
            template = template,
            retention = retention,
            onOutputDirClick = {
                requestSafOutputDir.launch(null)
            },
            onOutputDirReset = {
                prefs.outputDir = null
                reloadPrefs++
            },
            onTemplateClick = { newTemplate ->
                prefs.filenameTemplate = newTemplate
                reloadPrefs++
            },
            onTemplateReset = {
                prefs.filenameTemplate = null
                reloadPrefs++
            },
            onRetentionClick = { newRetention ->
                prefs.outputRetention = newRetention
                reloadPrefs++
            },
            onRetentionReset = {
                prefs.outputRetention = null
                reloadPrefs++
            },
            webDavLoaded = webDavLoaded,
            webDavSaving = webDavSaving,
            webDavSettings = webDavSettings,
            onWebDavSave = ::saveWebDavSettings,
            onWebDavEnabledChange = { enabled ->
                val settings = webDavSettings
                if (settings != null && settings.enabled != enabled) {
                    coroutineScope.launch {
                        saveWebDavSettings(enabled, settings.address, settings.username, settings.password)
                    }
                }
            },
            onWebDavUploads = {
                context.startActivity(Intent(context, WebDavUploadsActivity::class.java))
            },
            contentPadding = params.contentPadding,
        )
    }
}

private enum class WebDavDialogMode { EDIT_DESTINATION, ENABLE_UPLOAD }

@Composable
private fun OutputDirectoryContent(
    outputDir: Uri,
    template: Template,
    retention: Retention,
    onOutputDirClick: () -> Unit,
    onOutputDirReset: () -> Unit,
    onTemplateClick: (Template) -> Unit,
    onTemplateReset: () -> Unit,
    onRetentionClick: (Retention) -> Unit,
    onRetentionReset: () -> Unit,
    webDavLoaded: Boolean = true,
    webDavSaving: Boolean = false,
    webDavSettings: WebDavSettings? = null,
    onWebDavSave: suspend (Boolean, String, String, String) -> Boolean = { _, _, _, _ -> true },
    onWebDavEnabledChange: (Boolean) -> Unit = {},
    onWebDavUploads: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(),
) {
    val outputDirFormatted = remember(outputDir) { outputDir.formattedString }
    val syntaxColors = templateSyntaxColors()
    val templateFormatted = remember(syntaxColors, template) {
        syntaxColors.annotated(template.toString())
    }
    val (retentionSupported, retentionSummary) = buildRetentionSummary(template, retention)

    var showTemplateDialog by rememberSaveable { mutableStateOf(false) }
    var showRetentionDialog by rememberSaveable { mutableStateOf(false) }
    var webDavDialogMode by rememberSaveable { mutableStateOf<WebDavDialogMode?>(null) }
    val webDavAddress = webDavSettings?.address.orEmpty()
    val webDavEnabled = webDavSettings?.enabled == true
    val canEditWebDav = webDavLoaded && !webDavSaving

    PreferenceColumn(contentPadding = contentPadding) {
        item(key = "filename_template") {
            Preference(
                onClick = { showTemplateDialog = true },
                onLongClick = onTemplateReset,
                shapes = BetterSegmentedShapes.single(),
                title = { Text(text = stringResource(R.string.pref_filename_template_name)) },
                summary = { Text(text = templateFormatted) },
            )
        }

        item(key = "local_storage_section") {
            PreferenceCategory(title = { Text(text = stringResource(R.string.pref_local_storage)) })
        }

        item(key = "output_dir") {
            Preference(
                onClick = onOutputDirClick,
                onLongClick = onOutputDirReset,
                shapes = BetterSegmentedShapes.top(),
                title = { Text(text = stringResource(R.string.pref_local_directory)) },
                summary = { Text(text = outputDirFormatted) },
            )
        }

        item(key = "output_retention") {
            Preference(
                onClick = { showRetentionDialog = true },
                onLongClick = onRetentionReset,
                enabled = retentionSupported,
                shapes = BetterSegmentedShapes.bottom(),
                title = { Text(text = stringResource(R.string.pref_file_retention_name)) },
                summary = { Text(text = retentionSummary) },
            )
        }

        item(key = "webdav_section") {
            PreferenceCategory(title = { Text(text = stringResource(R.string.pref_webdav_name)) })
        }

        item(key = "webdav_enabled") {
            SwitchPreference(
                checked = webDavEnabled,
                onCheckedChange = { enabled ->
                    if (enabled && webDavAddress.isEmpty()) {
                        webDavDialogMode = WebDavDialogMode.ENABLE_UPLOAD
                    } else {
                        onWebDavEnabledChange(enabled)
                    }
                },
                enabled = canEditWebDav,
                shapes = BetterSegmentedShapes.top(),
                title = { Text(text = stringResource(R.string.webdav_enabled)) },
            )
        }

        item(key = "webdav_destination") {
            Preference(
                onClick = { webDavDialogMode = WebDavDialogMode.EDIT_DESTINATION },
                enabled = canEditWebDav,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.webdav_destination)) },
                summary = {
                    Text(text = webDavAddress.ifEmpty {
                        stringResource(R.string.webdav_destination_unset)
                    })
                },
            )
        }

        item(key = "webdav_uploads") {
            Preference(
                onClick = onWebDavUploads,
                enabled = webDavLoaded,
                shapes = BetterSegmentedShapes.bottom(),
                title = { Text(text = stringResource(R.string.webdav_uploads_title)) },
            )
        }
    }

    val dialogMode = webDavDialogMode
    if (dialogMode != null && webDavLoaded) {
        WebDavSettingsDialog(
            initialEnabled = webDavEnabled,
            enableOnSave = dialogMode == WebDavDialogMode.ENABLE_UPLOAD,
            initialAddress = webDavAddress,
            initialUsername = webDavSettings?.username.orEmpty(),
            initialPassword = webDavSettings?.password.orEmpty(),
            onSave = onWebDavSave,
            onDismiss = {
                webDavDialogMode = null
            },
        )
    }

    if (showTemplateDialog) {
        FilenameTemplateDialog(
            template = template,
            onSelect = { newTemplate ->
                onTemplateClick(newTemplate)
                showTemplateDialog = false
            },
            onDismiss = {
                showTemplateDialog = false
            },
            onReset = {
                onTemplateReset()
                showTemplateDialog = false
            },
        )
    }

    if (showRetentionDialog) {
        FileRetentionDialog(
            retention = retention,
            onSelect = { newRetention ->
                onRetentionClick(newRetention)
                showRetentionDialog = false
            },
            onDismiss = {
                showRetentionDialog = false
            }
        )
    }
}

@Composable
private fun buildRetentionSummary(template: Template, retention: Retention): Pair<Boolean, String> {
    val locations = template.findVariableRef(OutputFilenameGenerator.DATE_VAR, true)
    val retentionUsable = locations != null &&
            locations.second != setOf(Template.VariableRefLocation.Arbitrary)

    val summary = if (retentionUsable) {
        retention.toFormattedString(LocalResources.current)
    } else {
        stringResource(R.string.retention_unusable)
    }

    return retentionUsable to summary
}

@Preview(
    name = "Light Mode",
    showBackground = true,
)
@Preview(
    name = "Dark Mode",
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    showBackground = true,
)
@Composable
private fun PreviewOutputDirectoryScreen() {
    val uri = DocumentsContract.buildTreeDocumentUri(DOCUMENTSUI_AUTHORITY, "primary:Recordings")

    AppTheme {
        AppScreen(
            title = { Text(text = stringResource(R.string.pref_output_dir_name)) },
            onBack = {},
            onReset = {},
        ) { params ->
            OutputDirectoryContent(
                outputDir = uri,
                template = Preferences.DEFAULT_FILENAME_TEMPLATE,
                retention = DaysRetention(365U),
                onOutputDirClick = {},
                onOutputDirReset = {},
                onTemplateClick = {},
                onTemplateReset = {},
                onRetentionClick = {},
                onRetentionReset = {},
                contentPadding = params.contentPadding,
            )
        }
    }
}
