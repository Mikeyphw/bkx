package com.mikeyphw.bkx.android.feature.home

import android.net.Uri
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.PickerProviderKind
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy

/** One picker for all supported locations. Existing SAF imports are staged; destination grants
 * and new provider transports are not enabled here. The callback is bound to its launch request. */
@Composable
fun FilesystemBrowserDialog(
    state: FilesystemBrowserUiState,
    onEvent: (BkxHomeEvent) -> Unit,
    providerBusy: Boolean = false,
) {
    // Register both launchers even when the dialog is closed, so stale activity results can be
    // discarded by request identity rather than accidentally delivered to a newly opened picker.
    var pendingTree by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDocument by rememberSaveable { mutableStateOf<String?>(null) }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val id = pendingTree
        pendingTree = null
        if (id != null && uri != null) onEvent(BkxHomeEvent.CompleteFilesystemProviderSelection(id, PickerProviderKind.Tree, uri.toString()))
    }
    val documentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = pendingDocument
        pendingDocument = null
        if (id != null && uri != null) onEvent(BkxHomeEvent.CompleteFilesystemProviderSelection(id, PickerProviderKind.Document, uri.toString()))
    }
    if (!state.open) return
    val target = state.target ?: return
    var newFolderName by remember(state.requestId, state.currentPath) { mutableStateOf("") }
    var manualPath by remember(state.requestId, state.currentPath) { mutableStateOf(state.currentPath) }
    var showLocations by remember(state.requestId) { mutableStateOf(true) }
    var showManual by remember(state.requestId) { mutableStateOf(false) }
    val providerAvailable = !providerBusy && pendingTree == null && pendingDocument == null
    val parent = parentOf(state.currentPath)
    val canGoUp = state.currentPath.isNotBlank() && parent != state.currentPath && StoragePickerPolicy.acceptsPath(target, parent, state.boundary)
    fun navigate(path: String) {
        showLocations = false
        onEvent(BkxHomeEvent.NavigateFilesystem(path))
    }
    fun launchProvider(kind: PickerProviderKind) {
        if (!providerAvailable) return
        val id = state.requestId
        try {
            when (kind) {
                PickerProviderKind.Tree -> { pendingTree = id; treeLauncher.launch(null) }
                PickerProviderKind.Document -> { pendingDocument = id; documentLauncher.launch(arrayOf("*/*")) }
            }
        } catch (_: Exception) {
            pendingTree = null
            pendingDocument = null
            onEvent(BkxHomeEvent.FilesystemPickerError(id, "Android could not open the document picker. Try another location."))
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
                }
                if (showLocations) {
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
                            enabled = choice.enabled && (providerKind == null || providerAvailable),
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
                    }
                    if (state.choices.isEmpty()) item {
                        Text("No additional eligible locations discovered. Browse a path or use the Android picker when available.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                target.providerKind?.let { kind ->
                    item {
                        OutlinedButton(onClick = { launchProvider(kind) }, enabled = providerAvailable, modifier = Modifier.fillMaxWidth()) {
                            Text(if (kind == PickerProviderKind.Tree) "Android file picker · folder" else "Android file picker · file")
                        }
                        Text("Provider content is imported to temporary BKX staging. Direct provider destinations are not available yet.", style = MaterialTheme.typography.bodySmall)
                    }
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
                    state.storageEndpoint?.let { Text(StoragePickerPolicy.routeLabel(it), style = MaterialTheme.typography.labelSmall) }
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
