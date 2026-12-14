package com.mikeyphw.bkx.android.feature.home

import android.net.Uri
import android.app.Activity
import android.content.Intent
import com.mikeyphw.bkx.android.files.SafIntentFactory
import com.mikeyphw.bkx.android.files.AndroidExternalPicker
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.PickerProviderKind
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.storage.AndroidStorageVolumeWatcher
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.files.StorageLibrary
import com.mikeyphw.bkx.android.core.files.StorageLibraryPolicy
import com.mikeyphw.bkx.android.core.files.StorageLocationRef
import com.mikeyphw.bkx.android.core.files.LocationStatus
import com.mikeyphw.bkx.android.core.files.StorageCapability
import android.content.ClipData
import android.content.ClipboardManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** One picker for all supported locations. Existing SAF imports are staged; destination grants
 * and SAF output is restricted to archive destinations. The callback is bound to its launch request. */
@Composable
fun FilesystemBrowserDialog(
    state: FilesystemBrowserUiState,
    onEvent: (BkxHomeEvent) -> Unit,
    providerBusy: Boolean = false,
    storageLibrary: StorageLibrary = StorageLibrary(),
    storageLibraryReady: Boolean = false,
    storageLibraryError: String? = null,
    operationStates: List<String> = emptyList(),
) {
    // Register both launchers even when the dialog is closed, so stale activity results can be
    // discarded by request identity rather than accidentally delivered to a newly opened picker.
    val context = LocalContext.current
    var pendingTree by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDocument by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDocumentTransient by rememberSaveable { mutableStateOf(false) }
    // StartActivityForResult preserves the actual returned grant flags and ClipData.
    fun complete(id: String?, kind: PickerProviderKind, data: Intent?, transient: Boolean = false) {
        if (id == null) return
        if (data == null) {
            onEvent(BkxHomeEvent.FilesystemPickerError(id, "Android returned no selection."))
            return
        }
        val clip = data.clipData
        if ((clip?.itemCount ?: 0) > MAX_BACKUP_SOURCES) {
            onEvent(BkxHomeEvent.FilesystemPickerError(id, "Too many documents selected."))
            return
        }
        val uris = buildList {
            data.data?.let { add(it.toString()) }
            if (clip != null) for (index in 0 until clip.itemCount) {
                val uri = clip.getItemAt(index).uri
                if (uri == null) {
                    onEvent(BkxHomeEvent.FilesystemPickerError(id, "Android returned an invalid document selection."))
                    return
                }
                add(uri.toString())
            }
        }.distinct()
        val action = when {
            kind == PickerProviderKind.Tree -> ExternalPickerAction.OpenTree
            transient -> ExternalPickerAction.GetContent
            else -> ExternalPickerAction.OpenDocument
        }
        onEvent(BkxHomeEvent.CompleteFilesystemProviderBatch(id, kind, uris, AndroidExternalPicker.resultFlags(action, data.flags)))
    }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = pendingTree
        pendingTree = null
        if (result.resultCode == Activity.RESULT_OK) complete(id, PickerProviderKind.Tree, result.data)
    }
    val documentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = pendingDocument
        val transient = pendingDocumentTransient
        pendingDocument = null
        pendingDocumentTransient = false
        if (result.resultCode == Activity.RESULT_OK) complete(id, PickerProviderKind.Document, result.data, transient)
    }
    if (!state.open) return
    val target = state.target ?: return
    val latestEvent by rememberUpdatedState(onEvent)
    DisposableEffect(context, state.requestId) {
        val watcher = AndroidStorageVolumeWatcher.observe(context) { latestEvent(BkxHomeEvent.RefreshStorageVolumes(state.requestId)) }
        onDispose { watcher.close() }
    }
    var externalHandlers by remember(state.requestId, target) { mutableStateOf<List<ExternalPickerHandler>>(emptyList()) }
    var externalScanComplete by remember(state.requestId, target) { mutableStateOf(false) }
    LaunchedEffect(state.requestId, target, context) {
        externalHandlers = try {
            withContext(Dispatchers.IO) { AndroidExternalPicker.discover(context.applicationContext, target) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        externalScanComplete = true
    }
    var newFolderName by remember(state.requestId, state.currentPath) { mutableStateOf("") }
    var manualPath by remember(state.requestId, state.currentPath) { mutableStateOf(state.currentPath) }
    var showLocations by remember(state.requestId) { mutableStateOf(true) }
    var showManual by remember(state.requestId) { mutableStateOf(false) }
    var showSavedLocations by remember(state.requestId) { mutableStateOf(false) }
    var showDiagnostics by remember(state.requestId) { mutableStateOf(false) }
    var repairRef by remember(state.requestId) { mutableStateOf<StorageLocationRef?>(null) }
    var diagnosticCopyResult by remember(state.requestId) { mutableStateOf<String?>(null) }
    val pendingRepair = repairRef?.takeIf { it in storageLibrary.favorites }
    val currentRef = if (state.listingCurrent && !state.catalogRefreshing) StorageLibraryPolicy.folder(state.currentPath, state.storageLibraryCatalog) else null
    fun pin(providerUri: String? = null) {
        onEvent(BkxHomeEvent.PinStorageLocation(state.requestId, providerUri, pendingRepair))
        repairRef = null
    }
    val providerAvailable = !providerBusy && pendingTree == null && pendingDocument == null
    val parent = parentOf(state.currentPath)
    val canGoUp = state.currentPath.isNotBlank() && parent != state.currentPath &&
        (state.currentVolume?.endpoint as? com.mikeyphw.bkx.android.core.files.StorageEndpoint.RemovableVolume)?.let { !it.privileged || it.mountPath != state.currentPath } != false &&
        StoragePickerPolicy.acceptsPath(target, parent, state.boundary)
    fun navigate(path: String) {
        showLocations = false
        onEvent(BkxHomeEvent.NavigateFilesystem(path))
    }
    fun launchProvider(kind: PickerProviderKind, external: ExternalPickerHandler? = null) {
        if (!providerAvailable) return
        val id = state.requestId
        try {
            val intent = if (external != null) {
                require(external.action.kind == kind)
                AndroidExternalPicker.launchIntent(context, target, external)
            } else when (kind) {
                PickerProviderKind.Tree -> SafIntentFactory.openTree(write = target.destination)
                PickerProviderKind.Document -> SafIntentFactory.openDocument(multiple = target == com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget.BackupSource)
            }
            when (kind) {
                PickerProviderKind.Tree -> { pendingTree = id; treeLauncher.launch(intent) }
                PickerProviderKind.Document -> {
                    pendingDocument = id
                    pendingDocumentTransient = external?.action?.transientOnly == true
                    documentLauncher.launch(intent)
                }
            }
        } catch (_: Exception) {
            pendingTree = null
            pendingDocument = null
            pendingDocumentTransient = false
            onEvent(BkxHomeEvent.FilesystemPickerError(id, if (external == null) "Android could not open the document picker. Try another location." else "The selected file app could not be opened. Use the Android file picker or another location."))
        }
    }
    AlertDialog(
        onDismissRequest = { onEvent(BkxHomeEvent.CloseFilesystemBrowser) },
        title = { Text(if (target.destination) "Choose destination" else if (state.folderOnly) "Choose folder" else "Choose source") },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showLocations = !showLocations }) { Text(if (showLocations) "Hide locations" else "Locations") }
                        OutlinedButton(onClick = { showManual = !showManual }) { Text("Enter path") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showSavedLocations = !showSavedLocations }) { Text("Favorites / recent") }
                        OutlinedButton(onClick = { showDiagnostics = !showDiagnostics }) { Text("Diagnostics") }
                    }
                    storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (pendingRepair != null) {
                        Text("Replace the selected favorite by opening a new folder or choosing a currently granted provider below. This will not run a job.")
                        OutlinedButton(onClick = { repairRef = null }) { Text("Cancel replacement") }
                    }
                }
                if (showSavedLocations) {
                    item {
                        Text("Favorites", style = MaterialTheme.typography.titleSmall)
                        if (!storageLibraryReady) Text("Private location library is not loaded.")
                        else if (storageLibrary.favorites.isEmpty()) Text("No favorite locations yet. Open a folder and pin it, or pin a granted provider.")
                    }
                    items(storageLibrary.favorites, key = { "favorite:${it.kind}:${it.identity}" }) { ref ->
                        StorageLibraryRow(ref, state, providerAvailable, onOpen = { onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, ref)) },
                            onRemove = { onEvent(BkxHomeEvent.RemoveStorageFavorite(state.requestId, ref)) },
                            onRepair = { repairRef = ref })
                    }
                    item {
                        Text("Recently opened folders / retained provider selections", style = MaterialTheme.typography.titleSmall)
                        if (storageLibrary.recent.isEmpty()) Text("No recent locations.")
                        else OutlinedButton(onClick = { onEvent(BkxHomeEvent.ClearStorageVisits(state.requestId)) }) { Text("Clear recent locations") }
                    }
                    items(storageLibrary.recent, key = { "recent:${it.ref.kind}:${it.ref.identity}" }) { visit ->
                        StorageLibraryRow(visit.ref, state, providerAvailable, onOpen = { onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, visit.ref)) },
                            onRemove = { onEvent(BkxHomeEvent.ForgetStorageVisit(state.requestId, visit.ref)) })
                    }
                }
                if (showDiagnostics) item {
                    Text("Storage diagnostics", style = MaterialTheme.typography.titleSmall)
                    Text("Capabilities describe current observations, not a guarantee that an operation will succeed.")
                    val report = state.currentVolume?.capabilities ?: state.storageCapabilities
                    report?.let {
                        it.filesystemType?.let { type -> Text("Filesystem: $type") }
                        it.freeBytes?.let { bytes -> Text("Observed free space: $bytes bytes") }
                        it.maxFileBytes?.let { bytes -> Text("Observed maximum file: $bytes bytes") }
                        listOf(StorageCapability.List, StorageCapability.Read, StorageCapability.Write, StorageCapability.Seek, StorageCapability.AtomicPublication).forEach { cap ->
                            Text("${cap.name}: ${it[cap].state.name} · ${it[cap].reason}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("Recent operation outcomes (all operations): ${operationStates.take(5).joinToString().ifBlank { "none recorded" }}", style = MaterialTheme.typography.bodySmall)
                    Text("For full operation details and recovery, use Activity. Export includes only bounded counts and fixed diagnostic codes, not names, paths, URIs, UUIDs or raw errors.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        val reportText = StorageLibraryPolicy.diagnosticExport(storageLibrary, target, state.storageLibraryCatalog, state.boundary, state.catalogRefreshing, operationStates)
                        diagnosticCopyResult = try {
                            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: error("Clipboard unavailable")
                            clipboard.setPrimaryClip(ClipData.newPlainText("BKX redacted diagnostics", reportText))
                            "Redacted diagnostics copied."
                        } catch (_: Exception) { "Could not copy diagnostics." }
                    }, enabled = storageLibraryReady) { Text("Copy redacted diagnostics") }
                    diagnosticCopyResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (showLocations) {
                    item {
                        OutlinedButton(onClick = { onEvent(BkxHomeEvent.RefreshStorageVolumes(state.requestId)) }, enabled = !state.catalogRefreshing, modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.catalogRefreshing) "Refreshing storage…" else "Refresh USB / SD and other locations")
                        }
                        Text("Mounted USB and SD volumes appear here. Choose a provider folder if native access is unavailable.", style = MaterialTheme.typography.bodySmall)
                    }
                    items(state.choices, key = { "location:${it.endpoint}" }) { choice ->
                        val providerKind = when (choice.endpoint) {
                            is StorageEndpoint.SafTree -> PickerProviderKind.Tree
                            is StorageEndpoint.SafDocument -> PickerProviderKind.Document
                            else -> null
                        }
                        OutlinedButton(
                            onClick = {
                                if (providerKind != null) onEvent(BkxHomeEvent.CompleteFilesystemProviderSelection(state.requestId, providerKind, choice.path))
                                else navigate(choice.path)
                            },
                            enabled = choice.enabled && (providerKind == null || providerAvailable) && (!state.catalogRefreshing || choice.endpoint !is StorageEndpoint.RemovableVolume),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(choice.label)
                                Text(choice.routeLabel, style = MaterialTheme.typography.labelSmall)
                                // A content URI is opaque; don't display provider internals as a filesystem path.
                                if (providerKind == null) Text(choice.path, style = MaterialTheme.typography.bodySmall)
                                choice.unavailableReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                        if (providerKind != null) OutlinedButton(
                            onClick = { pin(choice.path) },
                            enabled = storageLibraryReady && choice.enabled && providerAvailable && !state.catalogRefreshing,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (pendingRepair == null) "Pin granted provider" else "Replace favorite with this provider") }
                    }
                    if (state.choices.isEmpty()) item {
                        Text("No additional eligible locations discovered. Browse a path or use the Android picker when available.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                StoragePickerPolicy.providerKinds(target).forEach { kind ->
                    item {
                        OutlinedButton(onClick = { launchProvider(kind) }, enabled = providerAvailable, modifier = Modifier.fillMaxWidth()) {
                            Text(if (kind == PickerProviderKind.Tree) "Android file picker · folder" else if (target == com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget.BackupSource) "Android file picker · files" else "Android file picker · file")
                        }
                        Text(if (target.destination) "Choose a writable provider folder. BKX stages the archive privately, then publishes a new verified backup folder. Read and write access must be retained." else "Provider content is copied into temporary BKX staging. Read grants are retained only when Android permits.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (showLocations && externalHandlers.isNotEmpty()) {
                    item { Text("Compatible file apps", style = MaterialTheme.typography.titleSmall) }
                    items(externalHandlers, key = { "external:${it.packageName}:${it.action}" }) { handler ->
                        OutlinedButton(
                            onClick = { launchProvider(handler.action.kind, handler) },
                            enabled = providerAvailable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                val selection = when (handler.action) {
                                    ExternalPickerAction.OpenTree -> "folder"
                                    ExternalPickerAction.OpenDocument -> "document picker"
                                    ExternalPickerAction.GetContent -> "temporary file import"
                                }
                                Text("${handler.displayName} · $selection")
                                Text(handler.packageName, style = MaterialTheme.typography.labelSmall)
                                Text(
                                    when {
                                        target.destination -> "Requires a persistent read/write document tree."
                                        handler.action.transientOnly -> "Temporary read import; no new persistent grant."
                                        else -> "Document selection; persistent read access if granted."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                } else if (showLocations && externalScanComplete && StoragePickerPolicy.providerKinds(target).isNotEmpty()) item {
                    Text("No compatible external picker advertised. The Android file picker remains available.", style = MaterialTheme.typography.bodySmall)
                }
                if (showManual) item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = manualPath, onValueChange = { manualPath = it }, label = { Text("Folder path") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedButton(onClick = { navigate(manualPath) }, enabled = StoragePickerPolicy.acceptsPath(target, manualPath, state.boundary), modifier = Modifier.fillMaxWidth()) { Text("Open folder") }
                    }
                }
                item {
                    Text(if (state.isRemote) "Current remote folder" else "Current folder", style = MaterialTheme.typography.labelMedium)
                    Text(state.currentPath.ifBlank { "Choose a location above" }, style = MaterialTheme.typography.bodySmall)
                    (state.currentVolume?.endpoint ?: state.storageEndpoint)?.let { Text(StoragePickerPolicy.routeLabel(it), style = MaterialTheme.typography.labelSmall) }
                    OutlinedButton(onClick = { pin() }, enabled = storageLibraryReady && currentRef != null && !state.volumeVerificationPending,
                        modifier = Modifier.fillMaxWidth()) { Text(if (pendingRepair == null) "Pin current folder" else "Replace favorite with current folder") }
                    if (state.listingCurrent && currentRef == null) Text("This folder lacks a safe persistent storage identity; it cannot be pinned.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { navigate(parent) }, enabled = canGoUp) { Text("Up") }
                        OutlinedButton(onClick = { onEvent(BkxHomeEvent.ToggleFilesystemHidden) }, enabled = state.currentPath.isNotBlank()) { Text(if (state.showHidden) "Hide dotfiles" else "Show dotfiles") }
                    }
                }
                if (state.isRemote && state.folderOnly && target.destination) item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = newFolderName, onValueChange = { newFolderName = it }, label = { Text("New folder name") }, singleLine = true, enabled = state.listingCurrent, modifier = Modifier.fillMaxWidth())
                        OutlinedButton(onClick = { onEvent(BkxHomeEvent.CreateFilesystemFolder(newFolderName)) }, enabled = newFolderName.trim().isNotEmpty() && state.listingCurrent, modifier = Modifier.fillMaxWidth()) { Text("Create folder here") }
                    }
                }
                item {
                    state.error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                        if (state.currentPath.isNotBlank()) OutlinedButton(onClick = { navigate(state.currentPath) }) { Text("Retry listing") }
                    }
                    if (state.loading) Text("Loading folders…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.volumeVerificationPending) Text("Checking removable volume identity…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.listingCurrent && state.entries.isEmpty()) Text("This folder is empty.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.listingCurrent && target.destination) state.selectionIssue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (state.listingCurrent) items(state.entries, key = { "entry:${it.path}" }) { entry ->
                    FilesystemEntryRow(entry, state, onEvent)
                }
                if (state.listingCurrent && state.nextOffset != null) item {
                    OutlinedButton(onClick = { onEvent(BkxHomeEvent.LoadMoreFilesystemEntries) }, modifier = Modifier.fillMaxWidth()) { Text("Load more entries") }
                }
            }
        },
        confirmButton = {
            if (target.allowCurrentFolder) Button(onClick = { onEvent(BkxHomeEvent.SelectFilesystemPath(state.currentPath, true)) }, enabled = state.canUseCurrentFolder) { Text("Use this folder") }
        },
        dismissButton = { OutlinedButton(onClick = { onEvent(BkxHomeEvent.CloseFilesystemBrowser) }) { Text("Cancel") } },
    )
}

@Composable
private fun StorageLibraryRow(ref: StorageLocationRef, state: FilesystemBrowserUiState, providerAvailable: Boolean,
                              onOpen: () -> Unit, onRemove: () -> Unit, onRepair: (() -> Unit)? = null) {
    val target = state.target ?: return
    val resolved = StorageLibraryPolicy.resolve(ref, target, state.storageLibraryCatalog, state.boundary, state.catalogRefreshing)
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(ref.displayName, style = MaterialTheme.typography.bodyMedium)
        Text("${ref.kind.name} · ${resolved.status.description}", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onOpen, enabled = resolved.status == LocationStatus.ReadyToCheck && providerAvailable && !state.volumeVerificationPending,
            modifier = Modifier.fillMaxWidth()) { Text(if (resolved.provider == null) "Open folder" else "Choose granted provider") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRemove) { Text(if (onRepair == null) "Forget" else "Unpin") }
            if (onRepair != null) OutlinedButton(onClick = onRepair) { Text("Replace") }
        }
    }
}

@Composable
private fun FilesystemEntryRow(entry: FilesystemBrowserEntry, state: FilesystemBrowserUiState, onEvent: (BkxHomeEvent) -> Unit) {
    val isDirectory = entry.kind == FilesystemEntryKind.Directory
    val canSelect = state.canSelect(entry.path, isDirectory)
    Row(
        modifier = Modifier.fillMaxWidth()
            .semantics { contentDescription = "${entry.kind.name} ${entry.path}" }
            .clickable(enabled = isDirectory || canSelect) {
                if (isDirectory) onEvent(BkxHomeEvent.NavigateFilesystem(entry.path))
                else if (canSelect) onEvent(BkxHomeEvent.SelectFilesystemPath(entry.path, false))
            }.padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.name, style = MaterialTheme.typography.bodyLarge)
            Text(entry.kind.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (canSelect && !isDirectory) OutlinedButton(onClick = { onEvent(BkxHomeEvent.SelectFilesystemPath(entry.path, false)) }) { Text("Choose") }
    }
}

private fun parentOf(path: String): String {
    if (path.startsWith("rclone://", ignoreCase = true)) {
        val uri = path.toUri()
        val host = uri.host ?: return path
        val current = uri.path.orEmpty().trimEnd('/')
        if (current.isBlank()) return path
        val parent = current.substringBeforeLast('/', "").ifBlank { "/" }
        return Uri.Builder().scheme("rclone").authority(host).path(parent).build().toString()
    }
    val normalized = path.trimEnd('/')
    if (normalized.isBlank() || normalized == "/") return path
    return normalized.substringBeforeLast('/', "").ifBlank { "/" }
}
