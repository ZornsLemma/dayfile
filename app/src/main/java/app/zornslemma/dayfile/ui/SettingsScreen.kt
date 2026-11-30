package app.zornslemma.dayfile.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.ui.components.ErrorDialog
import app.zornslemma.dayfile.ui.components.OptionDropdownField
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@SuppressLint("LocalContextGetResourceValueCall")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onAboutClick: () -> Unit,
    onBackupLogClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dayStartTime by viewModel.dayStartTime.collectAsStateWithLifecycle()
    val restoreState by viewModel.restoreState.collectAsStateWithLifecycle()
    val csvBomEnabled by viewModel.csvBomEnabled.collectAsStateWithLifecycle()
    val fileOpState by viewModel.fileOpState.collectAsStateWithLifecycle()
    val historyRetentionDays by viewModel.historyRetentionDays.collectAsStateWithLifecycle()
    val historyEmpty by viewModel.historyEmpty.collectAsStateWithLifecycle()
    val backupLocation by viewModel.backupLocation.collectAsStateWithLifecycle()
    val backupIntervalDays by viewModel.backupIntervalDays.collectAsStateWithLifecycle()
    val backupRetentionDays by viewModel.backupRetentionDays.collectAsStateWithLifecycle()
    val pendingBackupConfiguration by
        viewModel.pendingBackupConfiguration.collectAsStateWithLifecycle()
    val pendingBackupLocationChange by
        viewModel.pendingBackupLocationChange.collectAsStateWithLifecycle()
    val backupFailureNotifications by
        viewModel.backupFailureNotificationsDisplayed.collectAsStateWithLifecycle()
    val backupNotificationsAvailable by
        viewModel.backupNotificationsAvailable.collectAsStateWithLifecycle()
    var showTimePicker by rememberSaveable { mutableStateOf(false) }
    var pendingRestoreUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var showExportSheet by rememberSaveable { mutableStateOf(false) }
    var includeDisabled by rememberSaveable { mutableStateOf(false) }
    var showRestoreConfirm by rememberSaveable { mutableStateOf(false) }
    var showHistoryRetentionDialog by rememberSaveable { mutableStateOf(false) }
    var showBackupAutomationDialog by rememberSaveable { mutableStateOf(false) }
    var backupAutomationChecking by remember { mutableStateOf(false) }
    var backupAutomationSubmitting by remember { mutableStateOf(false) }
    var automationDecisionJob by remember { mutableStateOf<Job?>(null) }
    val automationScope = rememberCoroutineScope()
    var showClearHistoryConfirm by rememberSaveable { mutableStateOf(false) }
    var showNotificationSettingsDialog by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val timeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    val isoDate = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy_MM_dd"))
    val defaultBackupName = stringResource(R.string.default_backup_filename, isoDate)
    val defaultExportName = stringResource(R.string.default_export_filename, isoDate)

    // A rapid double tap on a row that launches a system picker (SAF) can stack two of them.
    // The picker covers this screen, so a second launch can never be deliberate: one shared
    // "a picker is already open" flag gates every launcher here, cleared when any of them
    // delivers a result. Plain remember (not rememberSaveable): if the process dies while a
    // picker is open the flag must reset rather than permanently disable the rows.
    var pickerInFlight by remember { mutableStateOf(false) }

    val backupLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            pickerInFlight = false
            uri?.let { viewModel.backup(it) }
        }

    val restoreLauncher =
        rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocument()) { uri
            ->
            pickerInFlight = false
            uri?.let { pendingRestoreUri = it }
        }

    val exportLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("text/csv")
        ) { uri ->
            pickerInFlight = false
            uri?.let { viewModel.export(it, includeDisabled) }
        }

    // Note that OpenDocumentTree() gives us access to child folders as well. We ignore this and
    // pretend it's access to the selected folder only, so if we previously wrote some automated
    // backups to .../foo/bar/ and we now have a grant to .../foo/, we consider those .../foo/bar/
    // automated backups as inaccessible for automatic deletion purposes even though they aren't.
    // This is probably the simplest implementation and also the simplest to explain to the user.
    val backupLocationLauncher =
        rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocumentTree()) {
            uri ->
            pickerInFlight = false
            uri?.let { viewModel.onBackupLocationSelected(it) }
        }

    // The failure-notification permission request. The switch's displayed state already
    // includes the runtime permission, so the launcher only fires when the user asks to turn
    // the feature on while the permission is missing (or was externally revoked). A grant
    // turns the setting on; a refusal - which may be a user denying the dialog, or the
    // platform silently auto-denying a request it will never show a dialog for, with no way
    // to tell which - leaves the setting off and shows the explanation dialog offering the
    // system settings page as the remaining path (docs/BACKUP_V2_NOTES.md, "Notifications
    // (phase 3)").
    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestPermission()) {
            granted ->
            viewModel.onNotificationPermissionRequestResult(granted) {
                showNotificationSettingsDialog = true
            }
        }

    // The tile's "not currently accessible" state depends on a grant that can be revoked
    // externally (cleared app data, unmounted volume), so re-verify whenever the screen
    // resumes, not just on entry and selection. The notification switch's permission and
    // availability ride the same hook: the realistic external-change path is the user
    // fiddling in system settings while backgrounded.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshBackupLocation()
                viewModel.refreshNotificationState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // File-op feedback contract (backup, export, clear-history): Success shows a snackbar,
    // Error shows a modal dialog - news the user must act on should not auto-dismiss; the
    // dialog's scrim blocks navigation away and every acknowledgment path consumes the
    // state, so an Error cannot be left behind a deliberate exit. The state is consumed
    // only after the snackbar has finished displaying, so a configuration change
    // mid-display (rotation, dark-mode toggle) re-runs this effect and the message
    // reappears - it reads as the message surviving the rotation. A deliberate exit
    // consumes the state first (navigateAway below), so returning later cannot resurrect
    // a stale success, which would read as a new operation having run. A popped entry
    // destroys the ViewModel together with the state, and process death loses it - both
    // silent, both deliberate (ViewModel ownership rather than rememberSaveable, per the
    // DEVELOPMENT.md state-ownership policy: a saved success would revive a stale message,
    // and a saved error would revive a dead dialog, after process death).
    LaunchedEffect(fileOpState) {
        when (val state = fileOpState) {
            is FileOpState.Success -> {
                val msg = context.getString(state.messageResId)
                snackbarHostState.showSnackbar(message = msg, withDismissAction = true)
                viewModel.consumeFileOpState()
            }
            else -> {}
        }
    }

    // Deliberate exits consume an unconsumed Success first (see the contract above). Only
    // Success: Error is sticky until acknowledged, and an Error landing moments after the
    // exit tap must still be delivered on return. Every navigation-causing exit on this
    // screen routes through this helper (the back arrow is not one: popping this entry
    // destroys the ViewModel together with the state), so a future exit cannot forget the
    // rule.
    val navigateAway: (exit: () -> Unit) -> Unit = { exit ->
        if (fileOpState is FileOpState.Success) {
            viewModel.consumeFileOpState()
        }
        exit()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    // dropUnlessResumed on navigation-causing clicks: see HomeScreen.
                    IconButton(onClick = dropUnlessResumed(block = onBack)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back_content_description),
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = modifier.fillMaxSize().padding(innerPadding).testTag("settings_list")
        ) {
            item {
                SettingsSectionHeader(title = stringResource(R.string.settings_section_general))
            }
            item {
                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(
                                R.string.settings_day_starts_at,
                                dayStartTime.format(timeFormatter),
                            )
                        )
                    },
                    modifier = Modifier.clickable { showTimePicker = true },
                )
            }

            item { SettingsSectionHeader(title = stringResource(R.string.settings_section_data)) }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_backup_title)) },
                    supportingContent = {
                        Text(stringResource(R.string.settings_backup_supporting))
                    },
                    modifier =
                        Modifier.clickable {
                            if (!pickerInFlight) {
                                pickerInFlight = true
                                backupLauncher.launch(defaultBackupName)
                            }
                        },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_restore_title)) },
                    supportingContent = {
                        Text(stringResource(R.string.settings_restore_supporting))
                    },
                    modifier = Modifier.clickable { showRestoreConfirm = true },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.export_title)) },
                    supportingContent = { Text(stringResource(R.string.export_supporting)) },
                    modifier = Modifier.clickable { showExportSheet = true },
                )
            }
            item {
                // The whole row toggles the setting; the Switch defers to it via
                // onCheckedChange = null so a tap on the switch isn't handled twice.
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_bom_title)) },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (csvBomEnabled) R.string.settings_bom_supporting_on
                                else R.string.settings_bom_supporting_off
                            )
                        )
                    },
                    trailingContent = { Switch(checked = csvBomEnabled, onCheckedChange = null) },
                    modifier = Modifier.clickable { viewModel.setCsvBomEnabled(!csvBomEnabled) },
                )
            }
            item {
                // Same shape as the Backup schedule/Backup location tiles: a static title
                // with the current selection as the subtitle, here the friendly duration
                // label (which also renders a stranded stored day count as a plain plural
                // rather than crashing).
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_history_retention_title))
                    },
                    supportingContent = { Text(historyRetentionOptionLabel(historyRetentionDays)) },
                    modifier = Modifier.clickable { showHistoryRetentionDialog = true },
                )
            }
            item {
                // Disabled while there is no history to clear.
                // ENHANCE: ChatGPT told me that a current alpha of Compose adds an enabled
                // parameter to ListItem. If true, we should use that once it's available to us
                // instead of using disabledAlpha.
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_clear_history_title))
                    },
                    supportingContent = {
                        Text(stringResource(R.string.settings_clear_history_supporting))
                    },
                    modifier =
                        Modifier.alpha(if (historyEmpty) disabledAlpha else 1f).clickable(
                            enabled = !historyEmpty
                        ) {
                            showClearHistoryConfirm = true
                        },
                )
            }

            item {
                SettingsSectionHeader(
                    title = stringResource(R.string.settings_section_automated_backups)
                )
            }
            item {
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_backup_location_title))
                    },
                    supportingContent = {
                        when (val state = backupLocation) {
                            is BackupLocationState.None ->
                                Text(stringResource(R.string.settings_backup_location_none))
                            is BackupLocationState.Available -> Text(state.displayName)
                            is BackupLocationState.Unavailable ->
                                Text(
                                    stringResource(
                                        R.string.settings_backup_location_unavailable,
                                        state.displayName,
                                    )
                                )
                        }
                    },
                    modifier =
                        Modifier.clickable {
                            if (!pickerInFlight) {
                                pickerInFlight = true
                                backupLocationLauncher.launch(null)
                            }
                        },
                )
            }

            item {
                // The combined automation tile (phase 4): frequency and deletion policy in
                // one dialog, so the deletion policy is confirmed in the same gesture that
                // activates the machinery - separate tiles allowed re-enabling automation
                // while a stale retention value applied, and the first, prompt backup would
                // have deleted against it before the user could express their intent.
                // Always enabled, no dependency gating: with no location the tracked table is
                // empty and the dialog is harmless, so the tile's function is never void
                // (the old frequency tile's four-state title matrix died with the merge -
                // docs/BACKUP_V2_NOTES.md, "The combined settings tile and dialog"). The
                // subtitle describes the operative state: with automation off a stored
                // retention value is inert, so it is not echoed there.
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_backup_automation_title))
                    },
                    supportingContent = {
                        Text(
                            backupAutomationSubtitle(
                                intervalDays = backupIntervalDays,
                                retentionDays = backupRetentionDays,
                            )
                        )
                    },
                    modifier =
                        Modifier.clickable {
                            // The warning sweep starts with the dialog, not at OK: it is
                            // independent of the values the user goes on to choose, so its
                            // latency hides behind the interaction.
                            viewModel.startRetentionSweep()
                            showBackupAutomationDialog = true
                        },
                )
            }
            item {
                // Always enabled: a preference, not an acting tile (only tiles whose function
                // is void without a prerequisite get dependency-disabled - see the combined
                // automation tile's always-enabled note). The displayed switch state is the
                // setting AND the runtime permission on API 33+, so it reads off whenever the
                // feature is not actually working, whatever the reason; clicking it always
                // means "turn this on".
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_backup_notifications_title))
                    },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (backupNotificationsAvailable) {
                                    R.string.settings_backup_notifications_supporting
                                } else {
                                    R.string.settings_backup_notifications_unavailable
                                }
                            )
                        )
                    },
                    trailingContent = {
                        Switch(checked = backupFailureNotifications, onCheckedChange = null)
                    },
                    modifier =
                        Modifier.clickable {
                            if (backupFailureNotifications) {
                                viewModel.setBackupFailureNotifications(false)
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(
                                    Manifest.permission.POST_NOTIFICATIONS
                                )
                            } else {
                                // No runtime permission exists on this API level; the setting
                                // alone governs whether notifications are attempted.
                                viewModel.setBackupFailureNotifications(true)
                            }
                        },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_backup_log_title)) },
                    modifier =
                        Modifier.clickable(
                            onClick = dropUnlessResumed(block = { navigateAway(onBackupLogClick) })
                        ),
                )
            }

            item { SettingsSectionHeader(title = stringResource(R.string.settings_section_about)) }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.title_about_app_name)) },
                    modifier =
                        Modifier.clickable(
                            onClick = dropUnlessResumed(block = { navigateAway(onAboutClick) })
                        ),
                )
            }
        }
    }

    if (showTimePicker) {
        val timePickerState =
            rememberTimePickerState(
                initialHour = dayStartTime.hour,
                initialMinute = dayStartTime.minute,
            )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.updateDayStartTime(
                            LocalTime.of(timePickerState.hour, timePickerState.minute)
                        )
                        showTimePicker = false
                    }
                ) {
                    Text(text = stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) {
                    Text(text = stringResource(android.R.string.cancel))
                }
            },
            text = { TimePicker(state = timePickerState) },
        )
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirm = false },
            title = { Text(stringResource(R.string.title_restore_from_backup)) },
            text = { Text(stringResource(R.string.message_restore_from_backup_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreConfirm = false
                        if (!pickerInFlight) {
                            pickerInFlight = true
                            restoreLauncher.launch(arrayOf("*/*"))
                        }
                    }
                ) {
                    Text(stringResource(R.string.button_select_backup_file))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (pendingRestoreUri != null) {
        AlertDialog(
            onDismissRequest = { pendingRestoreUri = null },
            title = { Text(stringResource(R.string.title_restore_from_backup)) },
            text = { Text(stringResource(R.string.message_restore_from_backup_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val uri = pendingRestoreUri!!
                        pendingRestoreUri = null
                        viewModel.restore(uri)
                    }
                ) {
                    Text(stringResource(R.string.button_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreUri = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showExportSheet) {
        ModalBottomSheet(
            onDismissRequest = { showExportSheet = false },
            sheetState = rememberModalBottomSheetState(),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                Text(
                    text = stringResource(R.string.export_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.export_include_disabled),
                        modifier = Modifier.weight(1f),
                    )

                    Switch(checked = includeDisabled, onCheckedChange = { includeDisabled = it })
                }

                Button(
                    onClick = {
                        showExportSheet = false
                        if (!pickerInFlight) {
                            pickerInFlight = true
                            exportLauncher.launch(defaultExportName)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    Text(stringResource(R.string.export_button))
                }
            }
        }
    }

    // Retention dialog: fixed-option dropdown (the same shape as the backup schedule
    // dialog's dropdowns). Nothing is written until OK, so the preselection cannot silently
    // change the operative value on its own.
    if (showHistoryRetentionDialog) {
        HistoryRetentionDialog(
            currentDays = historyRetentionDays,
            onConfirm = { days ->
                showHistoryRetentionDialog = false
                viewModel.updateHistoryRetentionDays(days)
            },
            onDismiss = { showHistoryRetentionDialog = false },
        )
    }

    // The combined automation dialog (phase 4): two fixed-option dropdowns, no switches and
    // no text fields (the frequency dialog's digits-only machinery was deleted with the
    // merge - the freedom had no user). Nothing reaches DataStore until OK.
    if (showBackupAutomationDialog || pendingBackupConfiguration != null) {
        BackupAutomationDialog(
            currentIntervalDays = backupIntervalDays,
            currentRetentionDays = backupRetentionDays,
            checking = backupAutomationChecking,
            submitting = backupAutomationSubmitting,
            warning = pendingBackupConfiguration,
            onWarningContinue = {
                showBackupAutomationDialog = false
                backupAutomationChecking = false
                backupAutomationSubmitting = false
                viewModel.onBackupRetentionWarningConfirmed()
            },
            onWarningCancel = {
                showBackupAutomationDialog = false
                backupAutomationChecking = false
                backupAutomationSubmitting = false
                viewModel.onBackupRetentionWarningCancelled()
            },
            onConfirm = { intervalDays, retentionDays ->
                // One submission only: the dialog stays open while the decision runs, so a
                // second tap must not start a second commit.
                if (!backupAutomationSubmitting) {
                    backupAutomationSubmitting = true
                    // The sweep usually finished while the dialog was open, so don't show
                    // "Checking…" for an instant; only show it when we actually have to wait.
                    if (!viewModel.isRetentionSweepComplete()) {
                        backupAutomationChecking = true
                    }
                    val decisionDeferred =
                        viewModel.onBackupAutomationConfirmed(intervalDays, retentionDays)
                    automationDecisionJob =
                        automationScope.launch {
                            val outcome =
                                try {
                                    decisionDeferred.await()
                                } catch (e: CancellationException) {
                                    // Dismissing the dialog cancels this await; onDismiss has
                                    // already reset the state and closed the dialog.
                                    throw e
                                } catch (e: Exception) {
                                    Log.e("SettingsScreen", "Backup automation decision failed", e)
                                    null
                                }
                            if (
                                outcome != SettingsViewModel.BackupAutomationDecision.WarnRequested
                            ) {
                                showBackupAutomationDialog = false
                                backupAutomationSubmitting = false
                            }
                            backupAutomationChecking = false
                            automationDecisionJob = null
                        }
                }
            },
            onDismiss = {
                // Cancel the await, not the ViewModel's work: a commit that has already
                // started must not be interrupted. The decision may still produce a warning;
                // that warning is separately cancellable.
                automationDecisionJob?.cancel()
                automationDecisionJob = null
                backupAutomationChecking = false
                backupAutomationSubmitting = false
                showBackupAutomationDialog = false
            },
        )
    }

    // A newly selected backup location whose folder holds tracked backups the current
    // retention policy would delete. The location is not committed until Continue, so the
    // scheduled worker (which reads the stored location) cannot delete the new folder's files
    // while this dialog is up.
    pendingBackupLocationChange?.let { pending ->
        BackupLocationWarningDialog(
            count = pending.prospectiveDeletionCount,
            onContinue = { viewModel.confirmBackupLocationChange() },
            onCancel = { viewModel.cancelBackupLocationChange() },
        )
    }

    // The deletion warning is rendered inside BackupAutomationDialog (same window/scrim), so
    // swapping from the automation form to the warning does not flicker the background.

    if (showClearHistoryConfirm) {
        AlertDialog(
            onDismissRequest = { showClearHistoryConfirm = false },
            title = { Text(stringResource(R.string.settings_clear_history_title)) },
            text = { Text(stringResource(R.string.settings_clear_history_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearHistoryConfirm = false
                        viewModel.clearAllHistory()
                    }
                ) {
                    Text(
                        stringResource(R.string.button_clear_history),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryConfirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    // Shown whenever a notification-permission request comes back refused - whether the user
    // denied the platform's dialog or the platform silently auto-denied one it will never
    // show. The wording is deliberately vague about which happened (see the string's
    // comment): it offers the system settings page as the remaining path without claiming to
    // know why the popup did not grant. Cancel changes nothing - the refusal stands and the
    // setting stays off.
    if (showNotificationSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showNotificationSettingsDialog = false },
            title = { Text(stringResource(R.string.settings_backup_notifications_title)) },
            text = { Text(stringResource(R.string.settings_backup_notifications_dialog_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNotificationSettingsDialog = false
                        viewModel.onEnableNotificationsViaSystemSettings {
                            openAppNotificationSettings(context)
                        }
                    }
                ) {
                    Text(stringResource(R.string.settings_backup_notifications_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNotificationSettingsDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    when (val state = restoreState) {
        // InProgress and RestartRequired deliberately render the same non-dismissable dialog:
        // it appears the moment the user confirms the restore (the ViewModel sets InProgress
        // synchronously before the work starts) and stays up through the restart countdown.
        // This closes the window in which the user could navigate out mid-restore — the
        // restore's blocking I/O does not respond to coroutine cancellation, so it would
        // otherwise complete with no UI left to show the restart prompt.
        //
        // The one thing that must differ is the wording for a restart-after-failure: the
        // replacement did NOT take effect, and telling the user their data is being applied
        // would be a lie. That variant still restarts, because the alternative is a crash on
        // the next database-backed screen (the process is holding a closed Room graph).
        RestoreState.InProgress,
        is RestoreState.RestartRequired -> {
            val restartFailed = state is RestoreState.RestartRequired && !state.restoredDataApplied
            AlertDialog(
                onDismissRequest = { /* prevent dismissal */ },
                title = { Text(stringResource(R.string.title_app_will_restart)) },
                text = {
                    Text(
                        stringResource(
                            if (restartFailed) R.string.message_restore_failed_restarting
                            else R.string.message_applying_restored_data
                        )
                    )
                },
                confirmButton = {},
            )
            // Only a completed restore starts the countdown; while InProgress the dialog
            // simply holds the screen.
            if (state is RestoreState.RestartRequired) {
                LaunchedEffect(Unit) {
                    delay(1500)
                    safeRestartApp(context)
                }
            }
        }
        is RestoreState.Error ->
            ErrorDialog(
                titleResId = R.string.title_restore_from_backup,
                messageResId = state.messageResId,
                technicalDetail = state.technicalDetail,
                onDismiss = viewModel::consumeRestoreState,
                formatArgs = state.formatArgs,
            )
        RestoreState.Idle -> {
            /* nothing */
        }
    }

    when (val state = fileOpState) {
        is FileOpState.Error ->
            ErrorDialog(
                titleResId = state.titleResId,
                messageResId = state.messageResId,
                technicalDetail = state.technicalDetail,
                onDismiss = viewModel::consumeFileOpState,
                formatArgs = state.formatArgs,
            )
        FileOpState.Idle -> {
            /* nothing */
        }
        is FileOpState.Success -> {
            /* handled by LaunchedEffect snackbar */
        }
    }
}

/**
 * Opens the app's notification settings page in system settings (API 26+, so always available on
 * this minSdk): the only remaining path to a grant once Android has stopped showing the runtime
 * permission dialog (docs/BACKUP_V2_NOTES.md, "Notifications (phase 3)"). The destination is
 * self-describing - the page's primary control is the app-wide notifications toggle - so no
 * explanatory dialog is sent ahead of it.
 */
private fun openAppNotificationSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        )
    } catch (e: ActivityNotFoundException) {
        Log.e("SettingsScreen", "No activity handles the notification settings intent", e)
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                // Exposed as a heading so TalkBack users can jump between sections.
                .semantics { heading() },
    )
}

// The combined automation dialog's fixed option sets (drafts; the option sets are an
// implementation decision recorded with phase 4 chunk 6). Fixed options beat free numbers
// for the same reasons the digits machinery was deleted: no keyboard interstitial, no
// validation, no 3-digit cap, and dropdown option length is nearly free. The retention set
// tops out at 366 days, ABOVE the backdating QA aid's 400-day offset, whose canary contract
// requires the backdate offset to exceed every option (a backdated row must expire under any
// option a QA session can pick) - DEBUG_BACKDATE_DAYS in BackupDebugFlags is kept ahead of
// the largest option here; revisit both together if the retention set grows again.
// 31 (not 30) matches the "1 month" = 31 days convention used by the retention labels, so a
// future rename of the frequency label to "1 month" does not leave stored settings inconsistent.
private val BACKUP_INTERVAL_OPTIONS = listOf(0, 1, 7, 14, 31)
private val BACKUP_RETENTION_OPTIONS = listOf(0, 7, 14, 31, 93, 183, 366)

// History's fixed option set: deliberately coarse (see the dialog comment) and capped at a
// month. 31 means "1 month", matching the backup retention dropdown so the shared
// fixed-duration labels read identically in both places.
private val HISTORY_RETENTION_OPTIONS = listOf(0, 1, 3, 7, 31)

/**
 * The history-retention dialog: one fixed-option dropdown, no text field. The old free-number input
 * (shipped v0.1, 0-999) is gone, but stored values keep working as-is - only this dialog's
 * preselection coerces, never the setting itself.
 */
@Composable
private fun HistoryRetentionDialog(
    currentDays: Int,
    onConfirm: (days: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    // Preselection coerces an off-list stored value to the smallest option that covers it
    // (docs/BACKUP_V2_NOTES.md: coerce-to-safer, not treat-as-missing). Rounding up can
    // only extend retention, so an absent-minded OK is safe - except above the largest
    // option, which clamps down to it; that is unavoidable once the option set is capped,
    // and reaching this dialog at all is a deliberate act. The selection is
    // rememberSaveable per DEVELOPMENT.md's state-ownership policy: the dialog stays open
    // across rotation, so a half-made selection is half-typed dialog input and must
    // restore rather than silently resetting to the coerced stored value.
    var selected by rememberSaveable {
        mutableStateOf(
            HISTORY_RETENTION_OPTIONS.firstOrNull { it >= currentDays }
                ?: HISTORY_RETENTION_OPTIONS.last()
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_history_retention_title)) },
        text = {
            OptionDropdownField(
                options = HISTORY_RETENTION_OPTIONS,
                selectedOption = selected,
                label = stringResource(R.string.settings_history_retention_label),
                optionLabel = { historyRetentionOptionLabel(it) },
                onOptionSelected = { selected = it },
                testTag = "settings_history_retention_field",
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

/**
 * The combined frequency-and-retention dialog (docs/BACKUP_V2_NOTES.md, "The combined settings tile
 * and dialog"): two fixed-option dropdowns, no switches. Nothing reaches DataStore until OK, so the
 * in-dialog dependency-disable below cannot reintroduce the sequencing trap the tile merge
 * removed - both values land atomically. Both fields carry M3 floating labels (the documented
 * exposed-dropdown pattern) with 16 dp between them, and the retention helper line is the retention
 * field's supportingText - attached to the field it describes, rather than floating under both.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackupAutomationDialog(
    currentIntervalDays: Int,
    currentRetentionDays: Int,
    checking: Boolean,
    submitting: Boolean,
    warning: SettingsViewModel.PendingBackupAutomationChange?,
    onWarningContinue: () -> Unit,
    onWarningCancel: () -> Unit,
    onConfirm: (intervalDays: Int, retentionDays: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    // A stored value not in the option set (dev devices only; nothing shipped) leaves no
    // option preselected, and OK commits only a real choice: it stays disabled until both
    // dropdowns hold one. The selections are rememberSaveable per DEVELOPMENT.md's
    // state-ownership policy - same reasoning as HistoryRetentionDialog: the dialog stays
    // open across rotation, so a half-made selection is half-typed dialog input and must
    // restore rather than silently resetting to the stored values.
    var selectedInterval by rememberSaveable {
        mutableStateOf(currentIntervalDays.takeIf { it in BACKUP_INTERVAL_OPTIONS })
    }
    var selectedRetention by rememberSaveable {
        mutableStateOf(currentRetentionDays.takeIf { it in BACKUP_RETENTION_OPTIONS })
    }
    // The in-dialog dependency-disable: the retention dropdown is disabled while the
    // frequency dropdown reads Off - the in-dialog selection, not the stored value -
    // because retention's function is genuinely void then: no pass ever runs while
    // automation is off, so an enabled control that silently does nothing on OK would be
    // the misleading rendering of that state. The stored retention value persists and is
    // shown disabled - not cleared - and re-enabling the frequency re-enables the dropdown
    // with the stored value.
    val retentionEnabled = selectedInterval != 0

    val isWarning = warning != null

    AlertDialog(
        onDismissRequest = { if (isWarning) onWarningCancel() else onDismiss() },
        title = {
            Text(
                stringResource(
                    if (isWarning) R.string.backup_retention_warning_title
                    else R.string.settings_backup_automation_title
                )
            )
        },
        text = {
            if (isWarning) {
                val count = warning?.prospectiveDeletionCount
                Text(
                    if (count == null) {
                        stringResource(R.string.backup_retention_warning_unknown)
                    } else {
                        pluralStringResource(
                            R.plurals.backup_retention_warning_message,
                            count,
                            count,
                        )
                    }
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    OptionDropdownField(
                        options = BACKUP_INTERVAL_OPTIONS,
                        selectedOption = selectedInterval,
                        label = stringResource(R.string.settings_backup_automation_frequency_label),
                        optionLabel = { backupFrequencyOptionLabel(it) },
                        onOptionSelected = { selectedInterval = it },
                        testTag = "settings_backup_automation_frequency_field",
                    )
                    OptionDropdownField(
                        options = BACKUP_RETENTION_OPTIONS,
                        selectedOption = selectedRetention,
                        label = stringResource(R.string.settings_backup_automation_retention_label),
                        optionLabel = { backupRetentionOptionLabel(it) },
                        onOptionSelected = { selectedRetention = it },
                        enabled = retentionEnabled,
                        testTag = "settings_backup_automation_retention_field",
                    )
                    if (checking) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp))
                            Text(stringResource(R.string.settings_backup_automation_checking))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (isWarning) {
                TextButton(onClick = onWarningContinue) {
                    Text(stringResource(R.string.button_continue))
                }
            } else {
                TextButton(
                    enabled =
                        !checking &&
                            !submitting &&
                            selectedInterval != null &&
                            selectedRetention != null,
                    onClick = {
                        onConfirm(
                            requireNotNull(selectedInterval),
                            requireNotNull(selectedRetention),
                        )
                    },
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (isWarning) onWarningCancel() else onDismiss() }) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

/**
 * The location-change warning: shown after the SAF picker returns a folder that holds tracked
 * backups the current retention policy would delete. Informational by design - the location is only
 * committed on Continue, so Cancel simply keeps the previous location. The count is the same
 * prospective sweep the retention warning uses; a null count means the sweep could not check (the
 * fail-closed unknown message).
 */
@Composable
private fun BackupLocationWarningDialog(count: Int?, onContinue: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.backup_location_warning_title)) },
        text = {
            if (count == null) {
                Text(stringResource(R.string.backup_retention_warning_unknown))
            } else {
                Text(pluralStringResource(R.plurals.backup_location_warning_message, count, count))
            }
        },
        confirmButton = {
            TextButton(onClick = onContinue) { Text(stringResource(R.string.button_continue)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun backupFrequencyOptionLabel(option: Int): String =
    when (option) {
        0 -> stringResource(R.string.settings_backup_automation_state_off)
        7 -> stringResource(R.string.settings_backup_automation_frequency_week)
        14 -> stringResource(R.string.settings_backup_automation_frequency_2_weeks)
        31 -> stringResource(R.string.settings_backup_automation_frequency_month)
        else ->
            pluralStringResource(
                R.plurals.settings_backup_automation_frequency_option,
                option,
                option,
            )
    }

@Composable
private fun backupRetentionOptionLabel(option: Int): String =
    when (option) {
        0 -> stringResource(R.string.settings_backup_automation_retention_keep_all_option)
        7 -> stringResource(R.string.option_7_days)
        14 -> stringResource(R.string.option_14_days)
        31 -> stringResource(R.string.option_31_days)
        93 -> stringResource(R.string.option_93_days)
        183 -> stringResource(R.string.option_183_days)
        366 -> stringResource(R.string.option_366_days)
        // Unreachable for the shipped option set (every option above has a branch), but this
        // mapping and the option list are two copies of the same fact and will drift apart
        // eventually. Render a plain day count rather than crash - a forgotten label branch
        // is a cosmetic oddity, not a fatal one.
        else -> pluralStringResource(R.plurals.option_days, option, option)
    }

@Composable
private fun historyRetentionOptionLabel(option: Int): String =
    when (option) {
        0 -> stringResource(R.string.settings_history_retention_briefly_option)
        1 -> stringResource(R.string.option_1_day)
        3 -> stringResource(R.string.option_3_days)
        7 -> stringResource(R.string.option_7_days)
        31 -> stringResource(R.string.option_31_days)
        // Same defensive fallback as the backup retention labels: unreachable while the
        // mapping and HISTORY_RETENTION_OPTIONS agree, but the two copies of the same fact
        // will drift apart eventually. Never reached in practice anyway - the dialog only
        // ever preselects from the option list.
        else -> pluralStringResource(R.plurals.option_days, option, option)
    }

/**
 * The tile's supporting text: the operative state as "frequency · retention". With automation off a
 * stored retention value is inert, so the subtitle says "not deleting old backups" rather than
 * echoing the stored day count - the disabled dropdown in the dialog is where the stored value
 * stays visible. The separator joins two localized fragments bare, like the worker's cleanup
 * summary join - a known compromise, drafts pending the wording pass.
 */
@Composable
private fun backupAutomationSubtitle(intervalDays: Int, retentionDays: Int): String {
    val frequency =
        when (intervalDays) {
            0 -> stringResource(R.string.settings_backup_automation_state_off)
            7 -> stringResource(R.string.settings_backup_frequency_week)
            14 -> stringResource(R.string.settings_backup_frequency_2_weeks)
            31 -> stringResource(R.string.settings_backup_frequency_month)
            else ->
                pluralStringResource(
                    R.plurals.settings_backup_frequency_days,
                    intervalDays,
                    intervalDays,
                )
        }
    val retention =
        when {
            intervalDays == 0 || retentionDays == 0 ->
                stringResource(R.string.settings_backup_automation_not_deleting)
            else -> backupRetentionSubtitleFragment(retentionDays)
        }
    return "$frequency · $retention"
}

/**
 * The subtitle's retention fragment for a retention that is actually deleting (non-zero, automation
 * on). Known day counts get their friendly "keep backups for …" strings; any other value - possible
 * after an option-set change leaves a stored count stranded - falls back to the plain days plural
 * rather than crashing or going blank.
 */
@Composable
private fun backupRetentionSubtitleFragment(retentionDays: Int): String =
    when (retentionDays) {
        7 -> stringResource(R.string.settings_backup_automation_keep_for_7_days)
        14 -> stringResource(R.string.settings_backup_automation_keep_for_14_days)
        31 -> stringResource(R.string.settings_backup_automation_keep_for_31_days)
        93 -> stringResource(R.string.settings_backup_automation_keep_for_93_days)
        183 -> stringResource(R.string.settings_backup_automation_keep_for_183_days)
        366 -> stringResource(R.string.settings_backup_automation_keep_for_366_days)
        else ->
            pluralStringResource(
                R.plurals.settings_backup_automation_keep_for,
                retentionDays,
                retentionDays,
            )
    }
