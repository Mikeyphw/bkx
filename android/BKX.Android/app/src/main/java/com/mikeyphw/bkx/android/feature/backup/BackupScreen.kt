package com.mikeyphw.bkx.android.feature.backup

import android.content.Context
import android.os.Build
import android.os.storage.StorageManager
import android.os.StatFs
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.app.BkxHomeUiState
import com.mikeyphw.bkx.android.app.BkxProductAction
import com.mikeyphw.bkx.android.app.actionGate
import com.mikeyphw.bkx.android.app.activeBackupReview
import com.mikeyphw.bkx.android.app.backupReviewInProgress
import com.mikeyphw.bkx.android.app.navigation.BackupRoute
import com.mikeyphw.bkx.android.app.navigation.BkxDestination
import com.mikeyphw.bkx.android.app.navigation.MoreRoute
import com.mikeyphw.bkx.android.app.ui.components.BkxDivider
import com.mikeyphw.bkx.android.app.ui.components.BkxKeyValue
import com.mikeyphw.bkx.android.app.ui.components.BkxOperationProgress
import com.mikeyphw.bkx.android.app.ui.components.BkxOutlinedSurface
import com.mikeyphw.bkx.android.app.ui.components.BkxPageHeader
import com.mikeyphw.bkx.android.app.ui.components.BkxSectionHeader
import com.mikeyphw.bkx.android.app.ui.components.BkxSettingSwitch
import com.mikeyphw.bkx.android.app.ui.components.BkxStatusPill
import com.mikeyphw.bkx.android.app.ui.components.BkxSurfaceCard
import com.mikeyphw.bkx.android.app.ui.theme.BkxTokens
import com.mikeyphw.bkx.android.core.backup.BackupCompression
import com.mikeyphw.bkx.android.core.backup.BackupEngineKind
import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.backup.BackupSplitPolicy
import com.mikeyphw.bkx.android.core.drive.GoogleDriveRcloneConfig
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.operations.ActiveOperationStatus
import com.mikeyphw.bkx.android.core.remotes.RcloneConfigManager
import com.mikeyphw.bkx.android.core.operations.OperationResultUiState
import com.mikeyphw.bkx.android.feature.home.formatBytes
import com.mikeyphw.bkx.android.feature.home.formatTime
import com.mikeyphw.bkx.android.feature.home.operationLabel
import com.mikeyphw.bkx.android.storage.BkxStorageLocations

@Composable
fun BackupScreen(
    state: BkxHomeUiState,
    onEvent: (BkxHomeEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(horizontal = BkxTokens.ScreenPadding, vertical = 8.dp)) {
            val routes = listOf(
                BackupRoute.Overview to "Create", BackupRoute.ImportChroot to "Import",
                BackupRoute.Jobs to "Jobs", BackupRoute.Snapshots to "Snapshots", BackupRoute.Repositories to "Repositories",
            )
            if (maxWidth < 520.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    routes.chunked(2).forEach { row ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { (route, label) ->
                                FilterChip(selected = state.backupRoute == route, onClick = { onEvent(BkxHomeEvent.OpenBackupRoute(route)) }, label = { Text(label) }, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    routes.forEach { (route, label) ->
                        FilterChip(selected = state.backupRoute == route, onClick = { onEvent(BkxHomeEvent.OpenBackupRoute(route)) }, label = { Text(label) }, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        when (state.backupRoute) {
            BackupRoute.Overview -> BackupCreateScreen(state, onEvent, Modifier.weight(1f))
            BackupRoute.ImportChroot -> ChrootImportScreen(state, onEvent, Modifier.weight(1f))
            BackupRoute.Jobs -> SavedJobsScreen(state, onEvent, Modifier.weight(1f))
            BackupRoute.Snapshots -> SnapshotsScreen(state, onEvent, Modifier.weight(1f))
            BackupRoute.Repositories -> RepositoriesScreen(state, onEvent, Modifier.weight(1f))
            BackupRoute.History -> BackupHistoryScreen(state, onEvent, Modifier.weight(1f))
        }
    }
}

@Composable
private fun BackupHistoryScreen(
    state: BkxHomeUiState,
    onEvent: (BkxHomeEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = BkxTokens.ScreenPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap),
    ) {
        BkxPageHeader("Backup history", "Replay a completed backup or transfer from its historical execution snapshot. Saved-job replays keep the exact job revision used by that run.")
        OutlinedButton(onClick = { onEvent(BkxHomeEvent.RefreshRuns) }, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
        if (state.recentRuns.isEmpty()) {
            BkxSurfaceCard { Text("No completed backup work yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else {
            state.recentRuns.forEach { run ->
                val replayable = run.replayable
                BkxSurfaceCard {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(operationLabel(run.operation), style = MaterialTheme.typography.titleMedium)
                            Text(formatTime(run.finishedAtEpochMillis ?: run.startedAtEpochMillis), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        BkxStatusPill(run.status.name.uppercase())
                    }
                    run.jobId?.let { BkxKeyValue("Saved job", it) }
                    if (run.summary.isNotBlank()) Text(run.summary, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (replayable) {
                        OutlinedButton(onClick = { onEvent(BkxHomeEvent.ReplayRun(run.requestId, run.jobId)) }, modifier = Modifier.fillMaxWidth()) { Text("Run again") }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupCreateScreen(
    state: BkxHomeUiState,
    onEvent: (BkxHomeEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val planning = state.backupPlanning
    val draft = planning.draft
    val capabilities = state.backendToolState.capabilities.toSet()
    val splitSupported = "archive.split" in capabilities
    val compressionSupported = draft.compression.requiredCapability in capabilities
    val remoteDestinationSelected = draft.destination?.stagedDirectoryPath?.startsWith("rclone://", ignoreCase = true) == true
    val remoteBackupSupported = "backup.remote" in capabilities
    val selectedCapabilitiesSupported = if (draft.engine == BackupEngineKind.Restic) {
        "backup.snapshot" in capabilities
    } else compressionSupported && (!draft.split.enabled || splitSupported) && (!remoteDestinationSelected || remoteBackupSupported)

    val reviewRequestId = state.activeBackupReview()?.requestId
    val activeBackup = state.operationRuntime.activeOperations.values
        .filter { it.requestId != reviewRequestId && it.operation in setOf("backup.create", "backup.snapshot") && it.status in setOf(ActiveOperationStatus.Queued, ActiveOperationStatus.Running, ActiveOperationStatus.Cancelling) }
        .maxByOrNull { it.lastSeenEpochMillis }
    val backupFeedback = state.operationFeedback[BkxDestination.Backup]
    var chooseSource by rememberSaveable { mutableStateOf(false) }
    var chooseDestination by rememberSaveable { mutableStateOf(false) }
    var showAdvancedSource by rememberSaveable { mutableStateOf(false) }
    var showAdvancedDestination by rememberSaveable { mutableStateOf(false) }
    var showRcloneBrowser by rememberSaveable { mutableStateOf(false) }
    var rcloneRemoteName by rememberSaveable { mutableStateOf("") }
    var rcloneStartPath by rememberSaveable { mutableStateOf("") }
    var showOptions by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val destinationFreeBytes = remember(draft.destination?.stagedDirectoryPath) {
        usableSpaceFor(context, draft.destination?.stagedDirectoryPath)
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val wide = maxWidth >= 800.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BkxTokens.ScreenPadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap),
        ) {
            BkxPageHeader(
                title = "Create backup",
                subtitle = "Choose a source, backup engine, and destination. Review the plan before anything is written.",
            )

            BackupOperationFeedback(activeBackup, backupFeedback?.result, draft.engine, onEvent)

            if (wide) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap)) {
                    Column(modifier = Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap)) {
                        BackupSourceSection(
                            state = state,
                            draft = draft,
                            expanded = chooseSource,
                            advanced = showAdvancedSource,
                            onExpandedChange = { chooseSource = it },
                            onAdvancedChange = { showAdvancedSource = it },
                            onProvider = { onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, BkxStorageLocations.SHARED_STORAGE)) },
                            onEvent = onEvent,
                        )
                        BackupEngineSection(state = state, draft = draft, onEvent = onEvent)
                        BackupDestinationSection(
                            state = state,
                            draft = draft,
                            expanded = chooseDestination,
                            advanced = showAdvancedDestination,
                            onExpandedChange = { chooseDestination = it },
                            onAdvancedChange = { showAdvancedDestination = it },
                            showRcloneBrowser = showRcloneBrowser,
                            onShowRcloneBrowserChange = { showRcloneBrowser = it },
                            rcloneRemoteName = rcloneRemoteName,
                            onRcloneRemoteNameChange = { rcloneRemoteName = it },
                            rcloneStartPath = rcloneStartPath,
                            onRcloneStartPathChange = { rcloneStartPath = it },
                            onEvent = onEvent,
                        )
                        BackupOptionsSection(
                            draft = draft,
                            capabilities = capabilities,
                            splitSupported = splitSupported,
                            expanded = showOptions,
                            onExpandedChange = { showOptions = it },
                            onEvent = onEvent,
                        )
                    }
                    Column(modifier = Modifier.weight(0.85f), verticalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap)) {
                        BackupReviewSection(
                            state = state,
                            selectedCapabilitiesSupported = selectedCapabilitiesSupported,
                            compressionSupported = compressionSupported,
                            splitSupported = splitSupported,
                            destinationFreeBytes = destinationFreeBytes,
                            activeBackup = activeBackup != null,
                            onEvent = onEvent,
                        )
                    }
                }
            } else {
                BackupSourceSection(
                    state = state,
                    draft = draft,
                    expanded = chooseSource,
                    advanced = showAdvancedSource,
                    onExpandedChange = { chooseSource = it },
                    onAdvancedChange = { showAdvancedSource = it },
                    onProvider = { onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, BkxStorageLocations.SHARED_STORAGE)) },
                    onEvent = onEvent,
                )
                BackupEngineSection(state = state, draft = draft, onEvent = onEvent)
                BackupDestinationSection(
                    state = state,
                    draft = draft,
                    expanded = chooseDestination,
                    advanced = showAdvancedDestination,
                    onExpandedChange = { chooseDestination = it },
                    onAdvancedChange = { showAdvancedDestination = it },
                    showRcloneBrowser = showRcloneBrowser,
                    onShowRcloneBrowserChange = { showRcloneBrowser = it },
                    rcloneRemoteName = rcloneRemoteName,
                    onRcloneRemoteNameChange = { rcloneRemoteName = it },
                    rcloneStartPath = rcloneStartPath,
                    onRcloneStartPathChange = { rcloneStartPath = it },
                    onEvent = onEvent,
                )
                BackupOptionsSection(
                    draft = draft,
                    capabilities = capabilities,
                    splitSupported = splitSupported,
                    expanded = showOptions,
                    onExpandedChange = { showOptions = it },
                    onEvent = onEvent,
                )
                BackupReviewSection(
                    state = state,
                    selectedCapabilitiesSupported = selectedCapabilitiesSupported,
                    compressionSupported = compressionSupported,
                    splitSupported = splitSupported,
                    destinationFreeBytes = destinationFreeBytes,
                    activeBackup = activeBackup != null,
                    onEvent = onEvent,
                )
            }
        }
    }
}

@Composable
private fun BackupOperationFeedback(
    activeBackup: com.mikeyphw.bkx.android.core.operations.ActiveOperation?,
    result: OperationResultUiState?,
    engine: BackupEngineKind,
    onEvent: (BkxHomeEvent) -> Unit,
) {
    if (activeBackup != null) {
        BkxSurfaceCard {
            BkxOperationProgress(
                title = "Backing up",
                phase = activeBackup.lastMessage.ifBlank { activeBackup.lastPhase },
                progress = activeBackup.progress,
                filesDone = activeBackup.filesDone,
                filesTotal = activeBackup.filesTotal,
                bytesDone = activeBackup.bytesDone,
                bytesTotal = activeBackup.bytesTotal,
            )
            BkxStatusPill(
                if (activeBackup.status == ActiveOperationStatus.Cancelling) "CANCELLING" else "RUNNING",
                if (activeBackup.status == ActiveOperationStatus.Cancelling) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            )
            if (activeBackup.cancelFilePath != null && activeBackup.status != ActiveOperationStatus.Cancelling) {
                OutlinedButton(
                    onClick = {
                        onEvent(
                            BkxHomeEvent.SubmitOperationCancellation(
                                requestId = activeBackup.requestId,
                                cancelFilePath = activeBackup.cancelFilePath,
                                cancelRequestId = "cancel-${System.currentTimeMillis()}",
                                requestedAtEpochMillis = System.currentTimeMillis(),
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cancel backup") }
            }
        }
        return
    }
    when (result) {
        is OperationResultUiState.Success -> BkxSurfaceCard {
            BkxStatusPill("BACKUP COMPLETE")
            Text(result.summary, style = MaterialTheme.typography.bodyLarge)
            OutlinedButton(onClick = {
                if (engine == BackupEngineKind.Restic) onEvent(BkxHomeEvent.OpenBackupRoute(BackupRoute.Snapshots))
                else onEvent(BkxHomeEvent.SelectDestination(BkxDestination.Archives))
            }, modifier = Modifier.fillMaxWidth()) {
                Text(if (engine == BackupEngineKind.Restic) "Open snapshots" else "Open archive library")
            }
        }
        is OperationResultUiState.Failed -> BkxSurfaceCard {
            BkxStatusPill("BACKUP FAILED", MaterialTheme.colorScheme.error)
            Text(result.failure.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            Text(result.failure.message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        is OperationResultUiState.Cancelled -> BkxSurfaceCard {
            BkxStatusPill("BACKUP CANCELLED", MaterialTheme.colorScheme.tertiary)
            Text(result.summary, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OperationResultUiState.NotStarted, null -> Unit
    }
}

@Composable
private fun BackupSourceSection(
    state: BkxHomeUiState,
    draft: BackupPlanDraft,
    expanded: Boolean,
    advanced: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onAdvancedChange: (Boolean) -> Unit,
    onProvider: () -> Unit,
    onEvent: (BkxHomeEvent) -> Unit,
) {
    BkxSectionHeader("1. What")
    BkxSurfaceCard {
        val source = draft.source
        if (source != null) {
            draft.sources.forEach { item ->
                if (item.kind == com.mikeyphw.bkx.android.core.backup.BackupSourceKind.Chroot) {
                    LocationSummary(item.label, "Managed by chrootctl", "Chroot")
                } else {
                    val path = item.filesystemPath.orEmpty()
                    val provider = item.originalUri != null
                    val access = if (item.providerGrant?.state == com.mikeyphw.bkx.android.core.files.UriGrantState.Active) "Retained read grant" else "Session import only"
                    LocationSummary(item.label, if (provider) access else path, if (item.providerStream != null) "Android SAF · direct stream" else if (provider) "Android SAF · staged" else locationKind(path, state.rootAvailable))
                }
                TextButton(onClick = { onEvent(BkxHomeEvent.RemoveBackupSource(item.identity)) }, enabled = !state.providerImportInProgress) { Text("Remove ${item.label}") }
            }
            if (draft.sources.any { it.providerStream != null }) TextButton(onClick = { onEvent(BkxHomeEvent.StageStreamingBackupSources) }, enabled = !state.providerImportInProgress) { Text("Stage provider documents") }
            TextButton(onClick = { onExpandedChange(!expanded) }, enabled = !state.providerImportInProgress) { Text(if (expanded) "Close choices" else "Add or change sources") }
        } else {
            Text("Choose what to back up", style = MaterialTheme.typography.titleMedium)
            Text("Pick files and folders, or back up a managed chroot with chrootctl.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { onExpandedChange(true) }) { Text("Choose source") }
        }
        if (expanded) {
            BkxDivider()
            LocationChoice("Internal storage", BkxStorageLocations.SHARED_STORAGE, "Shared storage") {
                onEvent(BkxHomeEvent.AddBackupSource(source(BkxStorageLocations.SHARED_STORAGE, "Internal storage")))
                onExpandedChange(false)
            }
            if (state.rootAvailable) {
                LocationChoice("Termux home", BkxStorageLocations.TERMUX_HOME, "Root") {
                    onEvent(BkxHomeEvent.AddBackupSource(source(BkxStorageLocations.TERMUX_HOME, "Termux home")))
                    onExpandedChange(false)
                }
                LocationChoice("Termux prefix", BkxStorageLocations.TERMUX_PREFIX, "Root") {
                    onEvent(BkxHomeEvent.AddBackupSource(source(BkxStorageLocations.TERMUX_PREFIX, "Termux prefix")))
                    onExpandedChange(false)
                }
            }
            BkxDivider()
            Text("Chroots", style = MaterialTheme.typography.titleSmall)
            val chrootctl = state.chrootctlReadiness
            when {
                state.chrootctlLoading -> Text("Checking root and chrootctl…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                chrootctl?.ready == true -> {
                    Text("chrootctl ready · ${chrootctl.backendVersion ?: chrootctl.moduleVersion ?: "compatible runtime"}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val installedChroots = state.chrootctlInventory.filter { it.installed }
                    if (installedChroots.isEmpty()) Text("No installed chroots were reported.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    installedChroots.forEach { record ->
                        LocationChoice(record.name, listOf(record.distro, record.releaseName, record.arch).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Managed chroot" }, "chrootctl") {
                            onEvent(BkxHomeEvent.SelectChrootBackupSource(record.name))
                            onExpandedChange(false)
                        }
                    }
                }
                chrootctl != null -> Text(chrootctl.detail, color = MaterialTheme.colorScheme.error)
                else -> Text("Check for root + chrootctl to show managed chroots.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = { onEvent(BkxHomeEvent.RefreshChrootctlSources) }, enabled = !state.chrootctlLoading, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.chrootctlLoading) "Checking chrootctl…" else "Detect chrootctl & chroots")
            }
            state.chrootctlMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            BkxDivider()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, draft.source?.takeIf { it.originalUri == null }?.filesystemPath ?: BkxStorageLocations.SHARED_STORAGE)) },
                    modifier = Modifier.weight(1f),
                ) { Text("Browse device") }
                OutlinedButton(onClick = onProvider, enabled = !state.providerImportInProgress, modifier = Modifier.weight(1f)) {
                    Text("Files & other apps")
                }
            }
            TextButton(onClick = { onAdvancedChange(!advanced) }) { Text(if (advanced) "Hide manual path" else "Manual path · Advanced") }
            if (advanced) {
                OutlinedTextField(
                    value = draft.source?.takeIf { it.originalUri == null }?.filesystemPath.orEmpty(),
                    onValueChange = { path ->
                        onEvent(
                            BkxHomeEvent.UpdateBackupDraft(
                                draft.copy(source = path.trim().takeIf { it.startsWith("/") }?.let { source(it, it.substringAfterLast('/').ifBlank { "Source" }) }, additionalSources = emptyList()),
                            ),
                        )
                    },
                    label = { Text("Replace all sources with filesystem path") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
            state.providerImportMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun BackupEngineSection(state: BkxHomeUiState, draft: BackupPlanDraft, onEvent: (BkxHomeEvent) -> Unit) {
    BkxSectionHeader("2. Backup with")
    BkxSurfaceCard {
        Text("Choose the backup model", style = MaterialTheme.typography.titleMedium)
        if (draft.source?.kind == com.mikeyphw.bkx.android.core.backup.BackupSourceKind.Chroot) {
            BkxStatusPill("CHROOTCTL NATIVE EXPORT", MaterialTheme.colorScheme.primary)
            Text("chrootctl owns chroot archive correctness; BKX verifies and publishes the resulting artifact to your selected destination.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text("BKX archive creates a portable archive. Restic creates an incremental snapshot in a repository.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = draft.engine == BackupEngineKind.Bakery, onClick = { onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(engine = BackupEngineKind.Bakery, repositoryId = null))) }, label = { Text("BKX archive") }, modifier = Modifier.weight(1f))
                FilterChip(selected = draft.engine == BackupEngineKind.Restic, onClick = { onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(engine = BackupEngineKind.Restic, destination = null))) }, label = { Text("Restic") }, modifier = Modifier.weight(1f))
            }
        }
        if (draft.engine == BackupEngineKind.Restic && state.repositories.items.isEmpty()) {
            Text("Create a repository before making a Restic snapshot.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BackupDestinationSection(
    state: BkxHomeUiState,
    draft: BackupPlanDraft,
    expanded: Boolean,
    advanced: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onAdvancedChange: (Boolean) -> Unit,
    showRcloneBrowser: Boolean,
    onShowRcloneBrowserChange: (Boolean) -> Unit,
    rcloneRemoteName: String,
    onRcloneRemoteNameChange: (String) -> Unit,
    rcloneStartPath: String,
    onRcloneStartPathChange: (String) -> Unit,
    onEvent: (BkxHomeEvent) -> Unit,
) {
    val context = LocalContext.current
    val rcloneSnapshot = remember(context, showRcloneBrowser) { RcloneConfigManager(context).snapshot() }
    val importedRemotes = rcloneSnapshot.profiles.filterNot { it.managedByBkx }
    BkxSectionHeader("3. Where")
    BkxSurfaceCard {
        if (draft.engine == BackupEngineKind.Restic) {
            val selected = state.repositories.items.firstOrNull { it.repositoryId == draft.repositoryId }
            if (selected != null) {
                LocationSummary(selected.name, selected.location, "Restic repository")
                TextButton(onClick = { onExpandedChange(!expanded) }) { Text(if (expanded) "Close choices" else "Change") }
            } else {
                Text("Choose a Restic repository", style = MaterialTheme.typography.titleMedium)
                Text("Snapshots are stored in a configured Restic repository.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { onExpandedChange(true) }) { Text("Choose repository") }
            }
            if (expanded) {
                BkxDivider()
                if (state.repositories.items.isEmpty()) {
                    Text("No repositories configured yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = { onEvent(BkxHomeEvent.OpenBackupRoute(BackupRoute.Repositories)) }, modifier = Modifier.fillMaxWidth()) { Text("Create repository") }
                } else state.repositories.items.forEach { repo ->
                    LocationChoice(repo.name, repo.location, "Restic · ${repo.backend}") {
                        onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(repositoryId = repo.repositoryId, destination = null)))
                        onExpandedChange(false)
                    }
                }
            }
            return@BkxSurfaceCard
        }
        val destination = draft.destination
        if (destination != null) {
            LocationSummary(destination.label, if (destination.providerDestination != null) "New verified backup folder" else if (destination.stagedDirectoryPath.equals(GoogleDriveRcloneConfig.rootUri, ignoreCase = true)) "My Drive / BKX" else destination.stagedDirectoryPath, if (destination.providerDestination != null) "Android SAF · staged publication" else locationKind(destination.stagedDirectoryPath, false))
            TextButton(onClick = { onExpandedChange(!expanded) }) { Text(if (expanded) "Close choices" else "Change") }
        } else {
            Text("Choose where to save the archive", style = MaterialTheme.typography.titleMedium)
            Text("Save locally or connect Google Drive for first-class cloud backup.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { onExpandedChange(true) }) { Text("Choose destination") }
        }
        if (expanded) {
            BkxDivider()
            val defaultPath = "${BkxStorageLocations.SHARED_STORAGE}/BKX"
            LocationChoice("BKX backups", defaultPath, "Internal storage") {
                onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(destination = destination(defaultPath, "BKX backups"))))
                onExpandedChange(false)
            }
            if (state.googleDrive.connected) {
                LocationChoice("Google Drive", "My Drive / BKX", "Cloud · BKX-managed connection") {
                    onEvent(
                        BkxHomeEvent.UpdateBackupDraft(
                            draft.copy(destination = BackupDestinationSelection("google-drive-bkx", "Google Drive", GoogleDriveRcloneConfig.rootUri)),
                        ),
                    )
                    onExpandedChange(false)
                }
            } else {
                BkxOutlinedSurface(
                    onClick = {
                        onEvent(BkxHomeEvent.SelectDestination(BkxDestination.More))
                        onEvent(BkxHomeEvent.OpenMoreRoute(MoreRoute.GoogleDrive))
                    },
                ) {
                    Text("Google Drive", style = MaterialTheme.typography.titleMedium)
                    Text("Connect once, then back up directly to BKX on Drive.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            LocationChoice(
                "Rclone remote",
                draft.destination?.stagedDirectoryPath?.takeIf { it.startsWith("rclone://", true) && !isManagedDriveLocation(it) } ?: "Choose a remote and folder",
                "Imported or custom remote · browse inside folders",
            ) {
                val current = draft.destination?.stagedDirectoryPath?.takeIf { it.startsWith("rclone://", true) && !isManagedDriveLocation(it) }
                if (current != null) {
                    val withoutScheme = current.removePrefix("rclone://")
                    onRcloneRemoteNameChange(withoutScheme.substringBefore('/'))
                    onRcloneStartPathChange(withoutScheme.substringAfter('/', ""))
                }
                onShowRcloneBrowserChange(true)
            }
            if (showRcloneBrowser) {
                BkxSurfaceCard {
                    Text("Choose an rclone remote", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Choose a configured remote, then browse to the exact folder you want to use.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (importedRemotes.isEmpty()) {
                        Text("No custom rclone remotes are configured yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Import an rclone.conf from More → rclone remotes, then return here.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        importedRemotes.forEach { profile ->
                            LocationChoice(profile.name, "rclone://${profile.name}", "Rclone remote · Browse folders") {
                                onRcloneRemoteNameChange(profile.name)
                                onRcloneStartPathChange("")
                                onEvent(BkxHomeEvent.OpenFilesystemBrowser(StoragePickerPolicy.backupDestinationTarget(draft.engine == BackupEngineKind.Bakery), "rclone://${profile.name}"))
                                onShowRcloneBrowserChange(false)
                            }
                        }
                    }
                    TextButton(onClick = { onShowRcloneBrowserChange(false) }) { Text("Close") }
                }
            }
            OutlinedButton(
                onClick = {
                    val start = draft.destination?.takeIf { it.providerDestination == null }?.stagedDirectoryPath
                        ?.takeIf { it.startsWith("/") || it.startsWith("rclone://", ignoreCase = true) }
                        ?: BkxStorageLocations.SHARED_STORAGE
                    onEvent(BkxHomeEvent.OpenFilesystemBrowser(StoragePickerPolicy.backupDestinationTarget(draft.engine == BackupEngineKind.Bakery), start))
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Browse storage") }
            TextButton(onClick = { onAdvancedChange(!advanced) }) { Text(if (advanced) "Hide manual path" else "Manual path · Advanced") }
            if (advanced) {
                OutlinedTextField(
                    value = draft.destination?.takeIf { it.providerDestination == null }?.stagedDirectoryPath.orEmpty(),
                    onValueChange = { path ->
                        onEvent(
                            BkxHomeEvent.UpdateBackupDraft(
                                draft.copy(destination = path.trim().takeIf {
                                    it.startsWith("/") || it.startsWith("rclone://", ignoreCase = true)
                                }?.let { destination(it, if (it.startsWith("rclone://", ignoreCase = true)) "Remote backup" else it.substringAfterLast('/').ifBlank { "Backup destination" }) }),
                            ),
                        )
                    },
                    label = { Text("Destination path") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
        }
    }
}

@Composable
private fun BackupOptionsSection(
    draft: BackupPlanDraft,
    capabilities: Set<String>,
    splitSupported: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onEvent: (BkxHomeEvent) -> Unit,
) {
    BkxSectionHeader("Options", if (expanded) "Done" else "Customize") { onExpandedChange(!expanded) }
    BkxSurfaceCard {
        Text(
            buildList {
                add(if (draft.engine == BackupEngineKind.Restic) "Restic snapshot" else draft.compression.displayLabel())
                if (draft.verification.verifyAfterCreate) add("Verify")
                if (draft.engine == BackupEngineKind.Bakery && draft.split.enabled) add("Split")
            }.joinToString(" · "),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            if (draft.filters.includeHidden) "Hidden files included; symbolic links are skipped safely." else "Hidden files excluded; symbolic links are skipped safely.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (expanded) {
            BkxDivider()
            if (draft.engine == BackupEngineKind.Bakery) {
            OutlinedTextField(
                value = draft.archiveName,
                onValueChange = { onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(archiveName = it))) },
                label = { Text("Backup name (optional)") },
                supportingText = { Text("BKX adds .bakery automatically.") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Text("Compression", style = MaterialTheme.typography.titleMedium)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BackupCompression.entries.forEach { compression ->
                    FilterChip(
                        selected = draft.compression == compression,
                        onClick = { onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(compression = compression))) },
                        enabled = compression.requiredCapability in capabilities,
                        label = { Text(compression.displayLabel()) },
                    )
                }
            }
            }
            BkxSettingSwitch(
                title = "Verify after backup",
                summary = if (draft.destination?.providerDestination != null) "Required: verify the archive and reopen the published provider copy." else if (draft.engine == BackupEngineKind.Restic) "Verify the new Restic snapshot before reporting success." else "Check the completed archive before reporting success.",
                checked = draft.verification.verifyAfterCreate || draft.destination?.providerDestination != null,
                enabled = draft.destination?.providerDestination == null,
                onCheckedChange = { enabled -> onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(verification = draft.verification.copy(verifyAfterCreate = enabled)))) },
            )
            BkxSettingSwitch(
                title = "Include hidden files",
                summary = "Include dotfiles and hidden configuration data.",
                checked = draft.filters.includeHidden,
                onCheckedChange = { enabled -> onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(filters = draft.filters.copy(includeHidden = enabled)))) },
            )
            if (draft.engine == BackupEngineKind.Bakery) {
            BkxSettingSwitch(
                title = "Split large backups",
                summary = if (draft.destination?.providerDestination != null) "SAF archive destinations require an unsplit archive until multipart provider restore is supported." else if (splitSupported) "Use 1 GiB parts manually. Confirmed FAT limits and a portable FUSE sizing policy apply automatically." else "This BKX engine does not support split archives.",
                checked = draft.split.enabled,
                enabled = splitSupported && draft.destination?.providerDestination == null,
                onCheckedChange = { enabled ->
                    onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(split = if (enabled) BackupSplitPolicy(true, 1024L * 1024L * 1024L) else BackupSplitPolicy())))
                },
            )
            }
        }
    }
}

@Composable
private fun BackupReviewSection(
    state: BkxHomeUiState,
    selectedCapabilitiesSupported: Boolean,
    compressionSupported: Boolean,
    splitSupported: Boolean,
    destinationFreeBytes: Long?,
    activeBackup: Boolean,
    onEvent: (BkxHomeEvent) -> Unit,
) {
    val planning = state.backupPlanning
    val draft = planning.draft
    val reviewGate = state.actionGate(BkxProductAction.ReviewBackup)
    val startGate = state.actionGate(BkxProductAction.StartBackup)
    val activeReview = state.activeBackupReview()
    val reviewing = state.backupReviewInProgress()
    BkxSectionHeader("Review")
    BkxSurfaceCard {
        BkxKeyValue("Sources", draft.sources.joinToString { it.label }.ifBlank { "Not selected" })
        BkxKeyValue("Engine", when (draft.engine) { BackupEngineKind.Restic -> "Restic snapshot"; BackupEngineKind.Chrootctl -> "chrootctl native export"; else -> "BKX archive" })
        BkxKeyValue("Destination", if (draft.engine == BackupEngineKind.Restic) state.repositories.items.firstOrNull { it.repositoryId == draft.repositoryId }?.name ?: "No repository selected" else draft.destination?.label ?: "Not selected")
        if (draft.engine == BackupEngineKind.Bakery) BkxKeyValue("Compression", draft.compression.displayLabel())
        planning.preview?.let { preview ->
            BkxDivider()
            Text("Preflight", style = MaterialTheme.typography.titleMedium)
            BkxKeyValue("Files", preview.filesTotal?.toString() ?: "—")
            BkxKeyValue("Source size", formatBytes(preview.bytesTotal))
            if (draft.destination?.stagedDirectoryPath?.startsWith("rclone://", ignoreCase = true) == true) {
                BkxKeyValue("Destination storage", "Managed by Google Drive")
            } else {
                BkxKeyValue(if (draft.destination?.providerDestination != null) "Free in temporary storage" else "Free at destination", formatBytes(destinationFreeBytes))
            }
            if (preview.bytesTotal != null && destinationFreeBytes != null && draft.destination?.stagedDirectoryPath?.startsWith("rclone://", ignoreCase = true) != true) {
                val enough = destinationFreeBytes > preview.bytesTotal
                BkxStatusPill(if (draft.destination?.providerDestination != null) { if (enough) "STAGING SPACE" else "LOW STAGING SPACE" } else if (enough) "ESTIMATE FITS" else "LOW ESTIMATED SPACE", if (enough) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
            preview.warnings.forEach { Text(it.message, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (!selectedCapabilitiesSupported) {
            Text(
                when {
                    !compressionSupported -> "The connected engine does not support ${draft.compression.displayLabel()} compression."
                    draft.split.enabled && !splitSupported -> "The connected engine does not support split archives."
                    draft.destination?.stagedDirectoryPath?.startsWith("rclone://", ignoreCase = true) == true && "backup.remote" !in state.backendToolState.capabilities ->
                        "The connected engine does not support remote backup destinations."
                    else -> "The selected options are not supported by this engine."
                },
                color = MaterialTheme.colorScheme.error,
            )
        }
        planning.validationIssues.forEach { Text(it.message, color = MaterialTheme.colorScheme.error) }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = { onEvent(BkxHomeEvent.RequestBackupPlan) },
                enabled = planning.canRequestPlan && selectedCapabilitiesSupported && reviewGate.allowed,
                modifier = Modifier.weight(1f),
            ) { Text(if (reviewing) "Reviewing…" else if (planning.preview == null) "Review" else "Refresh") }
            Button(
                onClick = { onEvent(BkxHomeEvent.CreateBackup) },
                enabled = planning.canCreateBackup && selectedCapabilitiesSupported && !activeBackup && startGate.allowed,
                modifier = Modifier.weight(1f),
            ) { Text("Start backup") }
        }
        if (draft.engine == BackupEngineKind.Chrootctl && draft.source?.kind == com.mikeyphw.bkx.android.core.backup.BackupSourceKind.Chroot && draft.destination != null) {
            OutlinedButton(
                onClick = { onEvent(BkxHomeEvent.SaveChrootExportJob) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save chroot export as job") }
            Text("Saved chroot exports can run manually or on a schedule. Imports always remain interactive.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (activeReview != null) {
            BkxOperationProgress(
                title = "Reviewing backup plan",
                phase = activeReview.lastMessage.ifBlank { activeReview.lastPhase },
                progress = activeReview.progress,
                filesDone = activeReview.filesDone,
                filesTotal = activeReview.filesTotal,
                bytesDone = activeReview.bytesDone,
                bytesTotal = activeReview.bytesTotal,
            )
            if (activeReview.cancelFilePath != null && activeReview.status != ActiveOperationStatus.Cancelling) {
                OutlinedButton(
                    onClick = {
                        onEvent(BkxHomeEvent.SubmitOperationCancellation(
                            requestId = activeReview.requestId,
                            cancelFilePath = activeReview.cancelFilePath,
                            cancelRequestId = "cancel-${System.currentTimeMillis()}",
                            requestedAtEpochMillis = System.currentTimeMillis(),
                        ))
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cancel review") }
            }
        } else if (reviewing) {
            Text("Preparing backup review…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        listOf(reviewGate, startGate).filter { it.reasonCode != "backup_review_in_progress" }
            .mapNotNull { it.message }.distinct().firstOrNull()?.let { gateMessage ->
                Text(gateMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        if (!reviewing && planning.preview == null && planning.canRequestPlan) {
            Text("Review scans the source and checks the backup plan before anything is written.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LocationSummary(label: String, path: String, supporting: String) {
    Text(label, style = MaterialTheme.typography.titleLarge)
    Text(supporting, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    Text(path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun LocationChoice(label: String, path: String, supporting: String, onClick: () -> Unit) {
    BkxOutlinedSurface(onClick = onClick) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text(supporting, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun source(path: String, label: String): BackupSourceSelection = BackupSourceSelection(
    sourceId = "preset-${path.hashCode()}",
    label = label,
    stagedPath = path,
)

private fun destination(path: String, label: String): BackupDestinationSelection = BackupDestinationSelection(
    destinationId = "path-${path.hashCode()}",
    label = label,
    stagedDirectoryPath = path,
)

private fun BackupCompression.displayLabel(): String = when (this) {
    BackupCompression.None -> "None"
    BackupCompression.Gzip -> "Gzip"
    BackupCompression.Zstd -> "Zstd"
}

private fun isManagedDriveLocation(path: String): Boolean =
    path.startsWith("rclone://", ignoreCase = true) &&
        path.substringAfter("://").substringBefore('/').equals(com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_REMOTE_NAME, ignoreCase = true)

private fun locationKind(path: String, rootAvailable: Boolean): String = when {
    isManagedDriveLocation(path) -> "Google Drive"
    path.startsWith("rclone://", ignoreCase = true) -> "Remote storage"
    path == BkxStorageLocations.TERMUX_HOME || path == BkxStorageLocations.TERMUX_PREFIX -> if (rootAvailable) "Root filesystem" else "Private filesystem"
    path.startsWith(BkxStorageLocations.SHARED_STORAGE) -> "Internal storage"
    else -> "Filesystem"
}

private fun usableSpaceFor(context: Context, path: String?): Long? {
    if (path.isNullOrBlank() || !path.startsWith('/')) return null
    var current: File? = File(path)
    while (current != null && !current.exists()) current = current.parentFile
    val existing = current ?: return null
    val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching {
            val storage = context.getSystemService(StorageManager::class.java)
            storage.getAllocatableBytes(storage.getUuidForPath(existing))
        }.getOrElse { StatFs(existing.absolutePath).availableBytes }
    } else {
        StatFs(existing.absolutePath).availableBytes
    }
    return bytes.takeIf { it > 0L }
}


@Composable
private fun ChrootImportScreen(state: BkxHomeUiState, onEvent: (BkxHomeEvent) -> Unit, modifier: Modifier = Modifier) {
    val ui = state.chrootImport
    val context = LocalContext.current
    var showImportRemotes by rememberSaveable { mutableStateOf(false) }
    val importRemotes = remember(context, showImportRemotes) { RcloneConfigManager(context).snapshot().profiles }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = BkxTokens.ScreenPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(BkxTokens.SectionGap),
    ) {
        BkxPageHeader("Import chroot", "Acquire and inspect an archive first. chrootctl owns archive validation and import; BKX never imports it as an ordinary filesystem restore.")
        BkxSurfaceCard {
            BkxSectionHeader("1. Archive", "Choose a local archive, BKX-managed Google Drive object, or another rclone:// remote object.")
            OutlinedTextField(value=ui.sourceLocation, onValueChange={ onEvent(BkxHomeEvent.SetChrootImportSource(it)) }, label={Text("Archive location")}, enabled=!ui.loading, modifier=Modifier.fillMaxWidth())
            Row(modifier=Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick={ onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.ChrootImportArchive, "/storage/emulated/0")) }, enabled=!ui.loading, modifier=Modifier.weight(1f)) { Text("Browse local") }
                OutlinedButton(onClick={ showImportRemotes=true }, enabled=!ui.loading, modifier=Modifier.weight(1f)) { Text("Browse cloud / remote") }
            }
            if(showImportRemotes) {
                BkxOutlinedSurface {
                    Text("Choose cloud / rclone storage", style=MaterialTheme.typography.titleMedium)
                    if(importRemotes.isEmpty()) Text("No rclone storage is configured. Connect Google Drive or import an rclone.conf, then return here.", color=MaterialTheme.colorScheme.onSurfaceVariant)
                    importRemotes.forEach { profile ->
                        val label = if (profile.managedByBkx) "Google Drive · ${profile.name}" else profile.name
                        OutlinedButton(onClick={ showImportRemotes=false; onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.ChrootImportArchive, "rclone://${profile.name}")) }, modifier=Modifier.fillMaxWidth()) { Text(label) }
                    }
                    TextButton(onClick={showImportRemotes=false}) { Text("Close") }
                }
            }
        }
        BkxSurfaceCard {
            BkxSectionHeader("2. Import choices", "These choices are bound to the inspection preview. Changing one requires inspection again.")
            OutlinedTextField(value=ui.requestedName, onValueChange={onEvent(BkxHomeEvent.SetChrootImportName(it))}, label={Text("Requested name (optional)")}, enabled=!ui.loading, modifier=Modifier.fillMaxWidth())
            Text("If a chroot with the same name exists", style=MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(selected=ui.conflict=="rename", onClick={onEvent(BkxHomeEvent.SetChrootImportConflict("rename"))}, label={Text("Rename")})
                FilterChip(selected=ui.conflict=="overwrite", onClick={onEvent(BkxHomeEvent.SetChrootImportConflict("overwrite"))}, label={Text("Overwrite")})
            }
            Text("Import strategy", style=MaterialTheme.typography.labelLarge)
            Row(modifier=Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("auto","staged","streaming").forEach { v -> FilterChip(selected=ui.strategy==v, onClick={onEvent(BkxHomeEvent.SetChrootImportStrategy(v))}, label={Text(v.replaceFirstChar { it.uppercase() })}) }
            }
        }
        Button(onClick={onEvent(BkxHomeEvent.PreviewChrootImport)}, enabled=!ui.loading && ui.sourceLocation.isNotBlank(), modifier=Modifier.fillMaxWidth()) { Text(if(ui.preview==null) "Inspect archive" else "Inspect again") }
        ui.progressMessage?.let { BkxOutlinedSurface { Text(it) } }
        ui.error?.let { BkxOutlinedSurface { Text(it, color=MaterialTheme.colorScheme.error) } }
        ui.preview?.let { preview ->
            val i=preview.inspection
            BkxSurfaceCard {
                BkxSectionHeader("3. Inspection", "Review chrootctl's archive inspection before any mutation.")
                BkxKeyValue("Suggested name", i.suggestedName)
                BkxKeyValue("System", listOf(i.distro, i.release, i.version).filter{it.isNotBlank()}.joinToString(" · ").ifBlank{"Unknown"})
                BkxKeyValue("Architecture", i.arch.ifBlank{"Unknown"})
                BkxKeyValue("Archive size", formatBytes(i.sourceBytes))
                BkxKeyValue("Expanded size", formatBytes(i.expandedBytes))
                BkxKeyValue("Metadata", i.metadataFidelity)
                BkxKeyValue("Checksum", when(i.checksumVerified){true->"Verified";false->"Failed";null->"Not reported"})
                preview.warnings.forEach { Text(it, color=MaterialTheme.colorScheme.tertiary) }
                preview.blockers.forEach { Text(it.message, color=MaterialTheme.colorScheme.error) }
            }
            if(preview.requiresLegacyOptIn) {
                BkxSurfaceCard {
                    BkxSectionHeader("Legacy archive", "This archive does not satisfy the current metadata contract. Compatibility is never enabled silently.")
                    BkxSettingSwitch("Allow legacy metadata", "Explicitly permit chrootctl's legacy compatibility path for this reviewed archive.", ui.allowLegacyMetadata, {onEvent(BkxHomeEvent.SetChrootImportLegacyAllowed(it))}, !ui.loading)
                }
            }
            BkxSurfaceCard {
                BkxSectionHeader("4. Confirm import", "Import changes the device's chroot state and registers the result with chrootctl. It cannot be scheduled or started implicitly.")
                if(!ui.confirmationArmed) {
                    OutlinedButton(onClick={onEvent(BkxHomeEvent.ArmChrootImportConfirmation)}, enabled=!ui.loading && preview.isExecutable && (!preview.requiresLegacyOptIn || ui.allowLegacyMetadata), modifier=Modifier.fillMaxWidth()) { Text("Review complete — enable import") }
                } else {
                    Text("Confirmation armed for this reviewed preview only.", color=MaterialTheme.colorScheme.tertiary)
                    Button(onClick={onEvent(BkxHomeEvent.ExecuteChrootImport)}, enabled=!ui.loading, modifier=Modifier.fillMaxWidth()) { Text("Import chroot") }
                }
            }
        }
        ui.resultMessage?.let { BkxSurfaceCard { Text(it) } }
        ui.retainedStagingId?.let {
            BkxSurfaceCard {
                BkxSectionHeader("Recovery staging retained", "BKX could not prove cleanup at the end of the operation. The opaque staging ID is kept for a guarded cleanup retry.")
                Text(it, style=MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick={onEvent(BkxHomeEvent.CleanupChrootImportStaging)}, enabled=!ui.loading, modifier=Modifier.fillMaxWidth()) { Text("Retry safe cleanup") }
            }
        }
    }
}
