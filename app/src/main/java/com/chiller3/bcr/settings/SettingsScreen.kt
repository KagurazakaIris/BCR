/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.chiller3.bcr.BuildConfig
import com.chiller3.bcr.DirectBootMigrationService
import com.chiller3.bcr.Logcat
import com.chiller3.bcr.Permissions
import com.chiller3.bcr.Preferences
import com.chiller3.bcr.R
import com.chiller3.bcr.extension.DOCUMENTSUI_AUTHORITY
import com.chiller3.bcr.extension.formattedString
import com.chiller3.bcr.format.AudioSource
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.format.NoParamInfo
import com.chiller3.bcr.format.RangedParamInfo
import com.chiller3.bcr.library.RecordingsActivity
import com.chiller3.bcr.output.DaysRetention
import com.chiller3.bcr.output.Retention
import com.chiller3.bcr.rule.RecordRulesActivity
import com.chiller3.bcr.transcription.QwenAsr
import com.chiller3.bcr.transcription.TinyAsrModels
import com.chiller3.bcr.transcription.TranscriptionEngine
import com.chiller3.bcr.transcription.TranscriptionJobService
import com.chiller3.bcr.transcription.TranscriptionModel
import com.chiller3.bcr.transcription.TranscriptionTasksActivity
import com.chiller3.bcr.ui.AppScreen
import com.chiller3.bcr.ui.BetterSegmentedShapes
import com.chiller3.bcr.ui.Preference
import com.chiller3.bcr.ui.PreferenceCategory
import com.chiller3.bcr.ui.PreferenceColumn
import com.chiller3.bcr.ui.PreferenceGap
import com.chiller3.bcr.ui.PreferencesChangedEffect
import com.chiller3.bcr.ui.SwitchPreference
import com.chiller3.bcr.ui.theme.AppTheme
import com.chiller3.bcr.webdav.WebDavQueue
import kotlinx.coroutines.delay

private const val TAG = "SettingsScreen"

private data class TranscriptionUiState(
    val engine: TranscriptionEngine,
    val language: String?,
    val supported: Boolean,
    val ready: Boolean,
    val downloading: Boolean,
    val progress: Int?,
)

private data class TranscriptionDownloadPrompt(
    val engine: TranscriptionEngine,
    val language: String?,
    val enableOnConfirm: Boolean,
)

private fun readTranscriptionState(context: Context): TranscriptionUiState {
    val selected = TranscriptionModel.selected(context)
    val supported = TranscriptionModel.isSupported(context, selected.engine)
    val ready = supported && TranscriptionModel.isReady(context, selected.engine, selected.language)
    val active = TranscriptionModel.activeDownload(context)
    val downloading = !ready && active != null &&
        active.engine == selected.engine &&
        active.key == TranscriptionModel.downloadKey(selected.engine, selected.language)
    val progress = if (downloading) active.progress.coerceIn(0, 100) else null

    return TranscriptionUiState(
        engine = selected.engine,
        language = selected.language,
        supported = supported,
        ready = ready,
        downloading = downloading,
        progress = progress,
    )
}

@Composable
fun SettingsScreen(viewModel: SettingsViewModel = viewModel()) {
    val context = LocalContext.current
    val resources = LocalResources.current

    val prefs = remember { Preferences(context) }
    var reloadPrefs by remember { mutableIntStateOf(0) }
    val callRecording = remember(reloadPrefs) {
        prefs.isCallRecordingEnabled && Permissions.haveRequired(context)
    }
    val outputDir = remember(reloadPrefs) { prefs.outputDirOrDefault }
    val retention = remember(reloadPrefs) { Retention.fromPreferences(prefs) }
    val savedFormat = remember(reloadPrefs) { Format.fromPreferences(prefs) }
    val minDuration = remember(reloadPrefs) { prefs.minDuration }
    val recordTelecomApps = remember(reloadPrefs) { prefs.recordTelecomApps }
    val recordDialingState = remember(reloadPrefs) { prefs.recordDialingState }
    val notificationOpenDir = remember(reloadPrefs) { prefs.notificationOpenDir }
    val showLauncherIcon = remember(reloadPrefs) { prefs.showLauncherIcon }
    val isDebugMode = remember(reloadPrefs) { prefs.isDebugMode }
    val forceDirectBoot = remember(reloadPrefs) { prefs.forceDirectBoot }
    val transcriptionEnabled = remember(reloadPrefs) { prefs.transcriptionEnabled }

    var transcriptionState by remember { mutableStateOf(readTranscriptionState(context)) }
    var showTranscriptionConsent by remember { mutableStateOf<TranscriptionDownloadPrompt?>(null) }
    var showModelDialog by rememberSaveable { mutableStateOf(false) }
    var showLanguageDialog by rememberSaveable { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var transcriptionResumed by remember {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        )
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> transcriptionResumed = true
                Lifecycle.Event.ON_PAUSE -> transcriptionResumed = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun refreshTranscription() {
        TranscriptionModel.refresh(context)
        transcriptionState = readTranscriptionState(context)
    }

    fun openModelPage(engine: TranscriptionEngine) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, TranscriptionModel.modelsPage(engine).toUri()))
        } catch (_: ActivityNotFoundException) {
            viewModel.addAlert(SettingsAlert.BrowserNotFound)
        }
    }

    fun cancelDownloadForDifferentTarget(engine: TranscriptionEngine, language: String?) {
        val active = TranscriptionModel.activeDownload(context) ?: return
        if (active.engine != engine || active.key != TranscriptionModel.downloadKey(engine, language)) {
            try {
                TranscriptionModel.cancelDownload(context)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel transcription model download", e)
            }
        }
    }

    fun maybePromptDownload(
        engine: TranscriptionEngine,
        language: String?,
        enableOnConfirm: Boolean,
    ) {
        if (!TranscriptionModel.isSupported(context, engine)) return
        if (TranscriptionModel.isReady(context, engine, language)) return
        if (TranscriptionModel.isDownloading(context, engine, language)) return
        showTranscriptionConsent = TranscriptionDownloadPrompt(engine, language, enableOnConfirm)
    }

    fun selectEngine(engine: TranscriptionEngine) {
        showModelDialog = false
        if (prefs.transcriptionEngine == engine) return
        val language = when (engine) {
            TranscriptionEngine.QWEN -> prefs.qwenLanguage?.takeIf { it in QwenAsr.KNOWN_LANGUAGES }
            TranscriptionEngine.TINYASR -> TinyAsrModels.normalizeLanguage(prefs.tinyAsrLanguage)
                ?: TinyAsrModels.defaultLanguage()
        }
        cancelDownloadForDifferentTarget(engine, language)
        prefs.transcriptionEngine = engine
        reloadPrefs++
        refreshTranscription()
        WebDavQueue(context).schedule()
        if (engine == TranscriptionEngine.TINYASR || prefs.transcriptionEnabled) {
            maybePromptDownload(engine, language, enableOnConfirm = false)
        }
    }

    fun selectLanguage(language: String?) {
        showLanguageDialog = false
        when (prefs.transcriptionEngine) {
            TranscriptionEngine.QWEN -> {
                prefs.qwenLanguage = language
                reloadPrefs++
                refreshTranscription()
            }
            TranscriptionEngine.TINYASR -> {
                val code = TinyAsrModels.normalizeLanguage(language) ?: return
                if (prefs.tinyAsrLanguage == code) return
                cancelDownloadForDifferentTarget(TranscriptionEngine.TINYASR, code)
                prefs.tinyAsrLanguage = code
                reloadPrefs++
                refreshTranscription()
                WebDavQueue(context).schedule()
                maybePromptDownload(TranscriptionEngine.TINYASR, code, enableOnConfirm = false)
            }
        }
    }

    LaunchedEffect(
        transcriptionResumed,
        transcriptionEnabled,
        transcriptionState.downloading,
        transcriptionState.engine,
        transcriptionState.language,
    ) {
        if (transcriptionResumed) {
            refreshTranscription()
            while (transcriptionState.downloading) {
                delay(500)
                refreshTranscription()
            }
        }
    }

    val requestPermissionRequired = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        // Call recording can still be enabled if optional permissions were not granted.
        if (granted.all { it.key !in Permissions.REQUIRED || it.value }) {
            prefs.isCallRecordingEnabled = true
            reloadPrefs++
        } else {
            context.startActivity(Permissions.getAppInfoIntent(context))
        }
    }
    val requestSettings = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        reloadPrefs++
    }
    val requestSafSaveLogs = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(Logcat.MIMETYPE),
    ) { uri ->
        uri?.let { viewModel.saveLogs(it) }
    }

    AppScreen(
        title = { Text(text = stringResource(R.string.app_name_full)) },
    ) { params ->
        LaunchedEffect(Unit) {
            viewModel.alerts.collect { alerts ->
                val alert = alerts.firstOrNull() ?: return@collect
                val msg = when (alert) {
                    is SettingsAlert.LogcatSucceeded -> resources.getString(
                        R.string.alert_logcat_success,
                        alert.uri.formattedString,
                    )
                    is SettingsAlert.LogcatFailed -> resources.getString(
                        R.string.alert_logcat_failure,
                        alert.uri.formattedString,
                        alert.error,
                    )
                    SettingsAlert.BrowserNotFound -> resources.getString(R.string.browser_not_found)
                    SettingsAlert.DocumentsUINotFound -> resources.getString(
                        R.string.documentsui_not_found,
                    )
                    is SettingsAlert.TranscriptionDownloadFailed -> resources.getString(
                        R.string.alert_transcription_download_failed,
                        alert.error,
                    )
                }

                params.snackbarHostState.showSnackbar(message = msg, withDismissAction = true)
                viewModel.acknowledgeFirstAlert()
            }
        }

        SettingsContent(
            callRecording = callRecording,
            outputDir = outputDir,
            retention = retention,
            savedFormat = savedFormat,
            minDuration = minDuration,
            recordTelecomApps = recordTelecomApps,
            recordDialingState = recordDialingState,
            notificationOpenDir = notificationOpenDir,
            showLauncherIcon = showLauncherIcon,
            isDebugMode = isDebugMode,
            forceDirectBoot = forceDirectBoot,
            transcriptionEnabled = transcriptionEnabled,
            transcriptionState = transcriptionState,
            onTranscriptionModel = { showModelDialog = true },
            onTranscriptionLanguage = { showLanguageDialog = true },
            onRecordings = { context.startActivity(Intent(context, RecordingsActivity::class.java)) },
            onTranscriptionTasks = {
                context.startActivity(Intent(context, TranscriptionTasksActivity::class.java))
            },
            onCallRecordingChange = { enabled ->
                if (!enabled || Permissions.haveRequired(context)) {
                    prefs.isCallRecordingEnabled = enabled
                    reloadPrefs++
                } else {
                    // Ask for optional permissions the first time only.
                    requestPermissionRequired.launch(Permissions.REQUIRED + Permissions.OPTIONAL)
                }
            },
            onRecordRulesSettings = {
                context.startActivity(Intent(context, RecordRulesActivity::class.java))
            },
            onOutputDirSettings = {
                requestSettings.launch(Intent(context, OutputDirectoryActivity::class.java))
            },
            onOutputDirOpen = {
                try {
                    context.startActivity(prefs.outputDirOrDefaultIntent)
                } catch (_: ActivityNotFoundException) {
                    viewModel.addAlert(SettingsAlert.DocumentsUINotFound)
                }
            },
            onOutputFormatSettings = {
                requestSettings.launch(Intent(context, OutputFormatActivity::class.java))
            },
            onMinDurationChange = { duration ->
                prefs.minDuration = duration
                reloadPrefs++
            },
            onRecordTelecomAppsChange = { enabled ->
                prefs.recordTelecomApps = enabled
                reloadPrefs++
            },
            onRecordDialingStateChange = { enabled ->
                prefs.recordDialingState = enabled
                reloadPrefs++
            },
            onNotificationOpenDirChange = { enabled ->
                prefs.notificationOpenDir = enabled
                reloadPrefs++
            },
            onShowLauncherIconChange = { enabled ->
                prefs.showLauncherIcon = enabled
                reloadPrefs++
            },
            onDebugModeChange = { enabled ->
                prefs.isDebugMode = enabled
                reloadPrefs++
            },
            onSourceRepoOpen = {
                val uri = BuildConfig.PROJECT_URL_AT_COMMIT.toUri()
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: ActivityNotFoundException) {
                    viewModel.addAlert(SettingsAlert.BrowserNotFound)
                }
            },
            onTranscriptionChange = { enabled ->
                if (enabled) {
                    if (transcriptionState.supported) {
                        if (transcriptionState.ready) {
                            prefs.transcriptionEnabled = true
                            WebDavQueue(context).schedule()
                            reloadPrefs++
                        } else {
                            showTranscriptionConsent = TranscriptionDownloadPrompt(
                                transcriptionState.engine,
                                transcriptionState.language,
                                enableOnConfirm = true,
                            )
                        }
                    }
                } else {
                    prefs.transcriptionEnabled = false
                    TranscriptionJobService.cancelPending(context)
                    if (!transcriptionState.ready) {
                        try {
                            TranscriptionModel.cancelDownload(context)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to cancel transcription model download", e)
                        }
                    }
                    reloadPrefs++
                    refreshTranscription()
                }
            },
            onTranscriptionRetry = {
                val selected = TranscriptionModel.selected(context)
                try {
                    TranscriptionModel.download(context, selected.engine, selected.language)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start transcription model download", e)
                    viewModel.addAlert(SettingsAlert.TranscriptionDownloadFailed(e.toString()))
                }
                refreshTranscription()
            },
            onForceDirectBootChange = { enabled ->
                prefs.forceDirectBoot = enabled
                reloadPrefs++
            },
            onMigrateDirectBoot = {
                context.startService(Intent(context, DirectBootMigrationService::class.java))
            },
            onSaveLogs = {
                requestSafSaveLogs.launch(Logcat.FILENAME_DEFAULT)
            },
            contentPadding = params.contentPadding,
        )
    }

    PreferencesChangedEffect(LocalLifecycleOwner.current) { key ->
        // This can be changed by the quick settings tile.
        if (key == Preferences.PREF_CALL_RECORDING) {
            reloadPrefs++
        }
    }

    if (showModelDialog) {
        TranscriptionModelDialog(
            current = transcriptionState.engine,
            qwenSupported = TranscriptionModel.isSupported(context, TranscriptionEngine.QWEN),
            tinyAsrSupported = TranscriptionModel.isSupported(context, TranscriptionEngine.TINYASR),
            onSelect = ::selectEngine,
            onDismiss = { showModelDialog = false },
        )
    }

    if (showLanguageDialog) {
        when (transcriptionState.engine) {
            TranscriptionEngine.QWEN -> QwenLanguageDialog(
                current = transcriptionState.language,
                onSelect = ::selectLanguage,
                onDismiss = { showLanguageDialog = false },
            )
            TranscriptionEngine.TINYASR -> TinyAsrLanguageDialog(
                current = transcriptionState.language ?: TinyAsrModels.defaultLanguage(),
                onSelect = { selectLanguage(it) },
                onDismiss = { showLanguageDialog = false },
            )
        }
    }

    showTranscriptionConsent?.let { prompt ->
        TranscriptionConsentDialog(
            engine = prompt.engine,
            language = prompt.language,
            onModelPage = { openModelPage(prompt.engine) },
            onConfirm = {
                showTranscriptionConsent = null
                if (prompt.enableOnConfirm) {
                    prefs.transcriptionEnabled = true
                    reloadPrefs++
                }
                try {
                    TranscriptionModel.download(context, prompt.engine, prompt.language)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start transcription model download", e)
                    if (prompt.enableOnConfirm) {
                        prefs.transcriptionEnabled = false
                        reloadPrefs++
                    }
                    viewModel.addAlert(SettingsAlert.TranscriptionDownloadFailed(e.toString()))
                }
                refreshTranscription()
            },
            onDismiss = {
                showTranscriptionConsent = null
            },
        )
    }
}

@Composable
private fun SettingsContent(
    callRecording: Boolean,
    outputDir: Uri,
    retention: Retention,
    savedFormat: Format.Companion.SavedFormat,
    minDuration: Int,
    recordTelecomApps: Boolean,
    recordDialingState: Boolean,
    notificationOpenDir: Boolean,
    showLauncherIcon: Boolean,
    isDebugMode: Boolean,
    forceDirectBoot: Boolean,
    transcriptionEnabled: Boolean,
    transcriptionState: TranscriptionUiState,
    onCallRecordingChange: (Boolean) -> Unit,
    onRecordRulesSettings: () -> Unit,
    onOutputDirSettings: () -> Unit,
    onOutputDirOpen: () -> Unit,
    onOutputFormatSettings: () -> Unit,
    onMinDurationChange: (Int) -> Unit,
    onRecordTelecomAppsChange: (Boolean) -> Unit,
    onRecordDialingStateChange: (Boolean) -> Unit,
    onNotificationOpenDirChange: (Boolean) -> Unit,
    onShowLauncherIconChange: (Boolean) -> Unit,
    onDebugModeChange: (Boolean) -> Unit,
    onSourceRepoOpen: () -> Unit,
    onTranscriptionModel: () -> Unit,
    onTranscriptionLanguage: () -> Unit,
    onTranscriptionChange: (Boolean) -> Unit,
    onTranscriptionRetry: () -> Unit,
    onForceDirectBootChange: (Boolean) -> Unit,
    onMigrateDirectBoot: () -> Unit,
    onSaveLogs: () -> Unit,
    onRecordings: () -> Unit = {},
    onTranscriptionTasks: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(),
) {
    var showMinDurationDialog by rememberSaveable { mutableStateOf(false) }

    PreferenceColumn(contentPadding = contentPadding) {
        item(key = "recordings_library") {
            Preference(
                onClick = onRecordings,
                shapes = BetterSegmentedShapes.top(),
                title = { Text(text = stringResource(R.string.pref_open_recordings)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "transcription_tasks") {
            Preference(
                onClick = onTranscriptionTasks,
                shapes = BetterSegmentedShapes.bottom(),
                title = { Text(text = stringResource(R.string.pref_open_transcription_tasks)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "general") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.pref_header_general)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "call_recording") {
            SwitchPreference(
                checked = callRecording,
                onCheckedChange = onCallRecordingChange,
                shapes = BetterSegmentedShapes.top(),
                title = { Text(text = stringResource(R.string.pref_call_recording_name)) },
                summary = { Text(text = stringResource(R.string.pref_call_recording_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "record_rules") {
            Preference(
                onClick = onRecordRulesSettings,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_record_rules_name)) },
                summary = { Text(text = stringResource(R.string.pref_record_rules_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "output_dir") {
            Preference(
                onClick = onOutputDirSettings,
                onLongClick = onOutputDirOpen,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_output_dir_name)) },
                summary = { Text(text = outputDirSummary(outputDir, retention)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "output_format") {
            Preference(
                onClick = onOutputFormatSettings,
                shapes = BetterSegmentedShapes.bottom(),
                title = { Text(text = stringResource(R.string.pref_output_format_name)) },
                summary = { Text(text = outputFormatSummary(savedFormat)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "advanced") {
            PreferenceGap(modifier = Modifier.animateItem())
        }

        item(key = "min_duration") {
            Preference(
                onClick = { showMinDurationDialog = true },
                shapes = BetterSegmentedShapes.top(),
                title = { Text(text = stringResource(R.string.pref_min_duration_name)) },
                summary = { Text(text = minDurationSummary(minDuration)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "record_telecom_apps") {
            SwitchPreference(
                checked = recordTelecomApps,
                onCheckedChange = onRecordTelecomAppsChange,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_record_telecom_apps_name)) },
                summary = { Text(text = stringResource(R.string.pref_record_telecom_apps_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "record_dialing_state") {
            SwitchPreference(
                checked = recordDialingState,
                onCheckedChange = onRecordDialingStateChange,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_record_dialing_state_name)) },
                summary = { Text(text = stringResource(R.string.pref_record_dialing_state_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "notification_open_dir") {
            SwitchPreference(
                checked = notificationOpenDir,
                onCheckedChange = onNotificationOpenDirChange,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_notification_open_dir_name)) },
                summary = { Text(text = stringResource(R.string.pref_notification_open_dir_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "show_launcher_icon") {
            SwitchPreference(
                checked = showLauncherIcon,
                onCheckedChange = onShowLauncherIconChange,
                shapes = BetterSegmentedShapes.bottom(),
                title = { Text(text = stringResource(R.string.pref_show_launcher_icon_name)) },
                summary = { Text(text = stringResource(R.string.pref_show_launcher_icon_desc)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "transcription") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.pref_header_transcription)) },
                modifier = Modifier.animateItem(),
            )
        }

        val transcriptionFailed = transcriptionState.supported
                && transcriptionEnabled
                && !transcriptionState.ready
                && !transcriptionState.downloading

        item(key = "transcription_switch") {
            SwitchPreference(
                checked = transcriptionEnabled,
                onCheckedChange = onTranscriptionChange,
                shapes = BetterSegmentedShapes.top(),
                enabled = transcriptionState.supported,
                title = { Text(text = stringResource(R.string.pref_transcription_name)) },
                summary = {
                    TranscriptionSummary(
                        state = transcriptionState,
                        enabled = transcriptionEnabled,
                    )
                },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "transcription_model") {
            Preference(
                onClick = onTranscriptionModel,
                shapes = BetterSegmentedShapes.middle(),
                title = { Text(text = stringResource(R.string.pref_transcription_model_name)) },
                summary = {
                    Text(
                        text = when (transcriptionState.engine) {
                            TranscriptionEngine.QWEN ->
                                stringResource(R.string.transcription_model_name_qwen) +
                                    " · " +
                                    stringResource(R.string.pref_transcription_model_qwen_desc)
                            TranscriptionEngine.TINYASR ->
                                stringResource(R.string.transcription_model_name_tinyasr) +
                                    " · " +
                                    stringResource(R.string.pref_transcription_model_tinyasr_desc)
                        },
                    )
                },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "transcription_language") {
            Preference(
                onClick = onTranscriptionLanguage,
                shapes = if (transcriptionFailed) {
                    BetterSegmentedShapes.middle()
                } else {
                    BetterSegmentedShapes.bottom()
                },
                title = { Text(text = stringResource(R.string.pref_transcription_language_name)) },
                summary = {
                    val language = transcriptionState.language
                    Text(
                        text = when (transcriptionState.engine) {
                            TranscriptionEngine.QWEN -> language?.let {
                                QwenAsr.displayName(it)
                            } ?: stringResource(R.string.transcription_language_auto)
                            TranscriptionEngine.TINYASR -> TinyAsrModels.displayName(
                                language ?: TinyAsrModels.defaultLanguage(),
                            )
                        },
                    )
                },
                modifier = Modifier.animateItem(),
            )
        }

        if (transcriptionFailed) {
            item(key = "transcription_retry") {
                Preference(
                    onClick = onTranscriptionRetry,
                    shapes = BetterSegmentedShapes.bottom(),
                    title = {
                        Text(text = stringResource(R.string.pref_transcription_retry_name))
                    },
                    summary = {
                        Text(text = stringResource(R.string.pref_transcription_retry_desc))
                    },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        item(key = "about") {
            PreferenceCategory(
                title = { Text(text = stringResource(R.string.pref_header_about)) },
                modifier = Modifier.animateItem(),
            )
        }

        item(key = "version") {
            Preference(
                onClick = onSourceRepoOpen,
                onLongClick = { onDebugModeChange(!isDebugMode) },
                shapes = BetterSegmentedShapes.single(),
                title = { Text(text = stringResource(R.string.pref_version_name)) },
                summary = { Text(text = versionSummary(isDebugMode)) },
                modifier = Modifier.animateItem(),
            )
        }

        if (isDebugMode) {
            item(key = "debug") {
                PreferenceCategory(
                    title = { Text(text = stringResource(R.string.pref_header_debug)) },
                    modifier = Modifier.animateItem(),
                )
            }

            item(key = "force_direct_boot") {
                SwitchPreference(
                    checked = forceDirectBoot,
                    onCheckedChange = onForceDirectBootChange,
                    shapes = BetterSegmentedShapes.top(),
                    title = { Text(text = stringResource(R.string.pref_force_direct_boot_name)) },
                    summary = { Text(text = stringResource(R.string.pref_force_direct_boot_desc)) },
                    modifier = Modifier.animateItem(),
                )
            }

            item(key = "migrate_direct_boot") {
                Preference(
                    onClick = onMigrateDirectBoot,
                    shapes = BetterSegmentedShapes.middle(),
                    title = { Text(text = stringResource(R.string.pref_migrate_direct_boot_name)) },
                    summary = { Text(text = stringResource(R.string.pref_migrate_direct_boot_desc)) },
                    modifier = Modifier.animateItem(),
                )
            }

            item(key = "save_logs") {
                Preference(
                    onClick = onSaveLogs,
                    shapes = BetterSegmentedShapes.bottom(),
                    title = { Text(text = stringResource(R.string.pref_save_logs_name)) },
                    summary = { Text(text = stringResource(R.string.pref_save_logs_desc)) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }

    if (showMinDurationDialog) {
        MinDurationDialog(
            minDuration = minDuration,
            onSelect = { duration ->
                onMinDurationChange(duration)
                showMinDurationDialog = false
            },
            onDismiss = {
                showMinDurationDialog = false
            },
        )
    }
}

@Composable
private fun TranscriptionSummary(
    state: TranscriptionUiState,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val downloadSize = remember(context, state.engine, state.language) {
        Formatter.formatShortFileSize(
            context,
            TranscriptionModel.downloadSizeBytes(state.engine, state.language),
        )
    }
    val languageName = when (state.engine) {
        TranscriptionEngine.QWEN -> state.language?.let { QwenAsr.displayName(it) }
            ?: stringResource(R.string.transcription_language_auto)
        TranscriptionEngine.TINYASR -> TinyAsrModels.displayName(
            state.language ?: TinyAsrModels.defaultLanguage(),
        )
    }

    when {
        !state.supported -> {
            Text(text = stringResource(R.string.pref_transcription_unsupported))
        }
        state.ready -> {
            Text(
                text = when (state.engine) {
                    TranscriptionEngine.QWEN ->
                        stringResource(R.string.pref_transcription_desc_ready)
                    TranscriptionEngine.TINYASR -> stringResource(
                        R.string.pref_transcription_desc_ready_tinyasr,
                        languageName,
                    )
                },
            )
        }
        state.downloading -> {
            val progress = state.progress
            Column {
                Text(
                    text = if (progress != null) {
                        when (state.engine) {
                            TranscriptionEngine.QWEN -> stringResource(
                                R.string.pref_transcription_downloading_progress,
                                progress,
                            )
                            TranscriptionEngine.TINYASR -> stringResource(
                                R.string.pref_transcription_downloading_progress_tinyasr,
                                languageName,
                                progress,
                            )
                        }
                    } else {
                        when (state.engine) {
                            TranscriptionEngine.QWEN ->
                                stringResource(R.string.pref_transcription_downloading)
                            TranscriptionEngine.TINYASR -> stringResource(
                                R.string.pref_transcription_downloading_tinyasr,
                                languageName,
                            )
                        }
                    },
                )
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            }
        }
        !enabled -> {
            Text(
                text = when (state.engine) {
                    TranscriptionEngine.QWEN -> stringResource(
                        R.string.pref_transcription_desc_download,
                        downloadSize,
                    )
                    TranscriptionEngine.TINYASR -> stringResource(
                        R.string.pref_transcription_desc_download_tinyasr,
                        languageName,
                        downloadSize,
                    )
                },
            )
        }
        else -> {
            Text(text = stringResource(R.string.pref_transcription_failed))
        }
    }
}

@Composable
private fun outputDirSummary(outputDir: Uri, retention: Retention) = buildString {
    append(stringResource(R.string.pref_output_dir_desc))
    append("\n\n")
    append(outputDir.formattedString)
    append(stringResource(R.string.summary_separator))
    append(retention.toFormattedString(LocalResources.current))
}

@Composable
private fun outputFormatSummary(savedFormat: Format.Companion.SavedFormat) = buildString {
    val resources = LocalResources.current

    val formatParam = savedFormat.param ?: savedFormat.format.paramInfo.default
    val sampleRate = savedFormat.sampleRate ?: savedFormat.format.sampleRateInfo.default

    val separator = stringResource(R.string.summary_separator)

    append(stringResource(R.string.pref_output_format_desc))
    append("\n\n")
    append(savedFormat.format.name)
    append(separator)

    when (val info = savedFormat.format.paramInfo) {
        is RangedParamInfo -> {
            append(info.format(resources, formatParam))
            append(separator)
        }
        NoParamInfo -> {}
    }

    append(savedFormat.format.sampleRateInfo.format(resources, sampleRate))
    append(separator)

    append(stringResource(savedFormat.audioSource.nameResId))
}

@Composable
private fun minDurationSummary(minDuration: Int) = if (minDuration == 0) {
    stringResource(R.string.pref_min_duration_desc_zero)
} else {
    LocalResources.current.getQuantityString(
        R.plurals.pref_min_duration_desc,
        minDuration,
        minDuration,
    )
}

@Composable
private fun versionSummary(isDebugMode: Boolean): String {
    val suffix = if (isDebugMode) "+debugmode" else ""

    return "${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}${suffix})"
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
private fun PreviewSettingsScreen() {
    val uri = DocumentsContract.buildTreeDocumentUri(DOCUMENTSUI_AUTHORITY, "primary:Recordings")
    val format = Format.all.first()
    val savedFormat = Format.Companion.SavedFormat(
        format = format,
        param = format.paramInfo.default,
        sampleRate = format.sampleRateInfo.default,
        audioSource = AudioSource.VOICE_UPLINK_DOWNLINK,
    )

    AppTheme {
        AppScreen(
            title = { Text(text = stringResource(R.string.app_name_full)) },
        ) { params ->
            SettingsContent(
                callRecording = true,
                outputDir = uri,
                retention = DaysRetention(365U),
                savedFormat = savedFormat,
                minDuration = 5,
                recordTelecomApps = false,
                recordDialingState = false,
                notificationOpenDir = false,
                showLauncherIcon = true,
                isDebugMode = true,
                forceDirectBoot = false,
                transcriptionEnabled = true,
                transcriptionState = TranscriptionUiState(
                    engine = TranscriptionEngine.QWEN,
                    language = null,
                    supported = true,
                    ready = false,
                    downloading = true,
                    progress = 42,
                ),
                onCallRecordingChange = {},
                onRecordRulesSettings = {},
                onOutputDirSettings = {},
                onOutputDirOpen = {},
                onOutputFormatSettings = {},
                onMinDurationChange = {},
                onRecordTelecomAppsChange = {},
                onRecordDialingStateChange = {},
                onNotificationOpenDirChange = {},
                onShowLauncherIconChange = {},
                onDebugModeChange = {},
                onSourceRepoOpen = {},
                onTranscriptionModel = {},
                onTranscriptionLanguage = {},
                onTranscriptionChange = {},
                onTranscriptionRetry = {},
                onForceDirectBootChange = {},
                onMigrateDirectBoot = {},
                onSaveLogs = {},
                contentPadding = params.contentPadding,
            )
        }
    }
}
