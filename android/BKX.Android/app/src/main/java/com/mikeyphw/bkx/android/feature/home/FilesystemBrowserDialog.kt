package com.mikeyphw.bkx.android.feature.home

import android.app.Activity
import android.content.Intent
import com.mikeyphw.bkx.android.files.SafIntentFactory
import com.mikeyphw.bkx.android.files.AndroidExternalPicker
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.PickerProviderKind
import com.mikeyphw.bkx.android.storage.AndroidStorageVolumeWatcher
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.files.StorageLibrary
import com.mikeyphw.bkx.android.core.files.StorageLibraryPolicy
import com.mikeyphw.bkx.android.core.files.StorageLocationRef
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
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
    var externalApps by remember(state.requestId, target) { mutableStateOf<List<StorageExternalAppItem>>(emptyList()) }
    var externalScanFailed by remember(state.requestId, target) { mutableStateOf(false) }
    var expandedExternalPackage by remember(state.requestId, target) { mutableStateOf<String?>(null) }
    var externalScanComplete by remember(state.requestId, target) { mutableStateOf(false) }
    LaunchedEffect(state.requestId, target, context) {
        externalScanComplete = false
        externalScanFailed = false
        externalApps = emptyList()
        expandedExternalPackage = null
        externalApps = try {
            withContext(Dispatchers.IO) { discoverStorageExternalApps(context.applicationContext, target) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            externalScanFailed = true
            emptyList()
        }
        externalScanComplete = true
    }
    var newFolderName by remember(state.requestId, state.currentPath) { mutableStateOf("") }
    var manualPath by rememberSaveable(state.requestId, state.currentPath) { mutableStateOf(state.currentPath) }
    var locationsRequested by rememberSaveable(state.requestId) { mutableStateOf(state.currentPath.isBlank()) }
    var showManual by rememberSaveable(state.requestId) { mutableStateOf(false) }
    var locationPageName by rememberSaveable(state.requestId) { mutableStateOf(StorageLocationPage.Main.name) }
    val locationPage = StorageLocationPage.valueOf(locationPageName)
    fun openLocationPage(page: StorageLocationPage) { locationPageName = page.name }
    var repairRef by remember(state.requestId) { mutableStateOf<StorageLocationRef?>(null) }
    var diagnosticCopyResult by remember(state.requestId) { mutableStateOf<String?>(null) }
    val pendingRepair = repairRef?.takeIf { it in storageLibrary.favorites }
    val currentRef = StorageSavedUiPolicy.currentRef(state)
    val favorite = StorageSavedUiPolicy.favorite(state, storageLibrary, storageLibraryReady, pendingRepair != null)
    var confirmClearRecent by remember(state.requestId) { mutableStateOf(false) }
    fun pin(providerUri: String? = null) {
        if (providerUri == null && currentRef == null) return
        onEvent(BkxHomeEvent.PinStorageLocation(state.requestId, providerUri, pendingRepair, if (providerUri == null) currentRef else null))
        repairRef = null
    }
    val providerAvailable = !providerBusy && pendingTree == null && pendingDocument == null
    val navigation = StoragePickerNavigationPolicy.resolve(state)
    fun openManualPath() {
        manualPath = state.currentPath
        showManual = true
    }
    fun navigate(path: String) {
        locationsRequested = false
        openLocationPage(StorageLocationPage.Main)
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
    var sortName by rememberSaveable(state.requestId) { mutableStateOf(StorageSort.Listing.name) }
    var descending by rememberSaveable(state.requestId) { mutableStateOf(false) }
    var foldersFirst by rememberSaveable(state.requestId) { mutableStateOf(false) }
    var filterName by rememberSaveable(state.requestId) { mutableStateOf(StorageKindFilter.All.name) }
    // Search text is directory-local; it does not follow the user to a different path.
    var query by remember(state.requestId, state.currentPath) { mutableStateOf("") }
    var showViewOptions by remember(state.requestId, state.currentPath) { mutableStateOf(false) }
    val viewOptions = StorageViewOptions(query, StorageSort.valueOf(sortName), descending, foldersFirst, StorageKindFilter.valueOf(filterName))
    val directoryView = remember(state, viewOptions) { StorageDirectoryViewPolicy.resolve(state, viewOptions) }
    val browseMemory = remember(state.requestId) { StorageBrowseMemory() }
    val browseKey = StorageSavedUiPolicy.browseKey(state, viewOptions)
    val browseScroll = key(state.requestId, state.currentPath, state.showHidden, viewOptions) { rememberLazyListState() }
    // Do not save the placeholder list while storage is refreshing or an old listing is invalid.
    LaunchedEffect(state.requestId, browseKey, state.listingCurrent, state.catalogRefreshing, state.volumeVerificationPending, browseScroll) {
        val location = browseKey ?: return@LaunchedEffect
        if (!state.listingCurrent || state.catalogRefreshing || state.volumeVerificationPending) return@LaunchedEffect
        browseMemory.read(location)?.let { saved ->
            // Index is an orientation hint, not a file identity or a selection. Clamp to available rows.
            val lastIndex = directoryView.entries.size + 1 +
                (if (state.isRemote && state.folderOnly && target.destination) 1 else 0) +
                (if (directoryView.more) 1 else 0)
            browseScroll.scrollToItem(saved.index.coerceAtMost(lastIndex), if (saved.index <= lastIndex) saved.offset else 0)
        }
        snapshotFlow { StorageBrowsePosition(browseScroll.firstVisibleItemIndex, browseScroll.firstVisibleItemScrollOffset) }
            .collect { browseMemory.write(location, it) }
    }
    val locationsScroll = key(state.requestId) { rememberLazyListState() }
    val favoritesScroll = key(state.requestId) { rememberLazyListState() }
    val recentScroll = key(state.requestId) { rememberLazyListState() }
    val externalScroll = key(state.requestId) { rememberLazyListState() }
    val diagnosticsScroll = key(state.requestId) { rememberLazyListState() }
    val detailScroll = when (locationPage) {
        StorageLocationPage.Main -> locationsScroll
        StorageLocationPage.Saved -> favoritesScroll
        StorageLocationPage.Recent -> recentScroll
        StorageLocationPage.External -> externalScroll
        StorageLocationPage.Diagnostics -> diagnosticsScroll
    }
    val locationItems = StoragePickerLocationPolicy.items(state, providerAvailable)
    val providerKinds = StoragePickerPolicy.providerKinds(target)
    val title = if (target.destination) "Choose destination" else if (state.folderOnly) "Choose folder" else "Choose source"
    val locationsContent: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            StorageLocationHeader(locationPage, state.catalogRefreshing,
                onBack = { openLocationPage(StorageLocationPage.Main) },
                onRefresh = { onEvent(BkxHomeEvent.RefreshStorageVolumes(state.requestId)) })
            LazyColumn(
                state = detailScroll,
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("storage-picker-locations-list"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                if (locationPage == StorageLocationPage.Main) {
                    item {
                        storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (pendingRepair != null) {
                            Text("Replace the selected favorite by opening a new folder or choosing a currently granted provider below. This will not run a job.")
                            TextButton(onClick = { repairRef = null }) { Text("Cancel replacement") }
                        }
                        if (state.catalogRefreshing) Text("Refreshing storage observations…", style = MaterialTheme.typography.bodySmall)
                    }
                    item(key = "saved-shortcuts") {
                        StorageLocationSectionTitle("Saved locations")
                        StorageLocationActionRow("Favorites", if (storageLibraryReady) "${storageLibrary.favorites.size} saved" else "Library not loaded",
                            onClick = { openLocationPage(StorageLocationPage.Saved) }, modifier = Modifier.testTag("storage-location-saved"))
                        StorageLocationActionRow("Recent", if (storageLibraryReady) "${storageLibrary.recent.size} recently opened" else "Library not loaded",
                            onClick = { openLocationPage(StorageLocationPage.Recent) }, modifier = Modifier.testTag("storage-location-recent"))
                    }
                    StorageLocationSection.entries.forEach { section ->
                        val group = locationItems.filter { it.section == section }
                        if (group.isNotEmpty()) {
                            item(key = "section:${section.name}") {
                                StorageLocationSectionTitle(section.title)
                                if (section == StorageLocationSection.Granted) Text("Observed permissions are rechecked when used; they do not prove provider access.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            items(group, key = { "location:${it.choice.endpoint}" }) { item ->
                                val choice = item.choice
                                StorageCatalogLocationRow(item,
                                    onOpen = {
                                        val kind = item.provider
                                        if (kind != null) onEvent(BkxHomeEvent.CompleteFilesystemProviderSelection(state.requestId, kind, choice.path))
                                        else navigate(choice.path)
                                    },
                                    onPin = if (item.provider != null) ({ pin(choice.path) }) else null,
                                    pinEnabled = storageLibraryReady && choice.enabled && providerAvailable && !state.catalogRefreshing,
                                    replacing = pendingRepair != null)
                            }
                        }
                    }
                    if (locationItems.isEmpty()) item {
                        Text("No eligible storage locations discovered. Enter a path or use an available Android picker.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (providerKinds.isNotEmpty()) {
                        item { StorageLocationSectionTitle("Other locations") }
                        providerKinds.forEach { kind ->
                            item(key = "android-picker:$kind") {
                                StorageLocationActionRow(
                                    if (kind == PickerProviderKind.Tree) "Android file picker · folder" else if (target == com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget.BackupSource) "Android file picker · files" else "Android file picker · file",
                                    StorageAccessPolicy.picker(target, if (kind == PickerProviderKind.Tree) ExternalPickerAction.OpenTree else ExternalPickerAction.OpenDocument).lines.joinToString("\n"),
                                    enabled = providerAvailable, onClick = { launchProvider(kind) }, modifier = Modifier.testTag("storage-location-android:$kind"))
                            }
                        }
                        item {
                            StorageLocationActionRow("Open with another app", when { externalScanFailed -> "Discovery unavailable"; externalScanComplete -> "${externalApps.size} compatible apps"; else -> "Discovering compatible file apps…" },
                                onClick = { openLocationPage(StorageLocationPage.External) }, modifier = Modifier.testTag("storage-location-external"))
                        }
                    }
                    item {
                        StorageLocationSectionTitle("Tools")
                        StorageLocationActionRow("Enter path", null, onClick = { openManualPath() }, modifier = Modifier.testTag("storage-location-path"))
                        StorageLocationActionRow("Diagnostics", null, onClick = { openLocationPage(StorageLocationPage.Diagnostics) }, modifier = Modifier.testTag("storage-location-diagnostics"))
                    }
                }
                if (locationPage == StorageLocationPage.Saved || locationPage == StorageLocationPage.Recent) {
                    val favoritesPage = locationPage == StorageLocationPage.Saved
                    item(key = "saved-library-status") {
                        storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (!storageLibraryReady) Text("Private location library is not loaded.")
                        else if (favoritesPage && storageLibrary.favorites.isEmpty()) Text("No favorites yet. Use the star while browsing a folder, or pin a granted provider.")
                        else if (!favoritesPage && storageLibrary.recent.isEmpty()) Text("No recent locations.")
                        if (!favoritesPage && storageLibraryReady && storageLibrary.recent.isNotEmpty()) {
                            TextButton(onClick = { confirmClearRecent = true }, modifier = Modifier.testTag("storage-clear-recent")) { Text("Clear recent locations") }
                        }
                    }
                    if (storageLibraryReady && favoritesPage) items(storageLibrary.favorites, key = { "favorite:${it.kind}:${it.identity}" }) { ref ->
                        StorageSavedLocationRow(ref, state, providerAvailable, current = currentRef == ref,
                            onOpen = { locationsRequested = false; openLocationPage(StorageLocationPage.Main); onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, ref)) },
                            onRemove = { onEvent(BkxHomeEvent.RemoveStorageFavorite(state.requestId, ref)) },
                            onRepair = { repairRef = ref; openLocationPage(StorageLocationPage.Main) })
                    }
                    if (storageLibraryReady && !favoritesPage) items(storageLibrary.recent, key = { "recent:${it.ref.kind}:${it.ref.identity}" }) { visit ->
                        StorageSavedLocationRow(visit.ref, state, providerAvailable, current = currentRef == visit.ref, visitedAt = visit.at,
                            onOpen = { locationsRequested = false; openLocationPage(StorageLocationPage.Main); onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, visit.ref)) },
                            onRemove = { onEvent(BkxHomeEvent.ForgetStorageVisit(state.requestId, visit.ref)) })
                    }
                }
                if (locationPage == StorageLocationPage.Diagnostics) item {
                    Text("Storage diagnostics", style = MaterialTheme.typography.titleSmall)
                    Text("Capabilities describe current observations, not a guarantee that an operation will succeed.")
                    val report = if (!state.catalogRefreshing && !state.volumeVerificationPending && state.listingCurrent) {
                        state.currentVolume?.capabilities ?: state.storageCapabilities
                    } else null
                    if (report == null) Text("Current capability observations unavailable.", style = MaterialTheme.typography.bodySmall)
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
                if (locationPage == StorageLocationPage.External) {
                    item { state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) } }
                    if (externalApps.isNotEmpty()) {
                        item { StorageLocationSectionTitle("Compatible file apps") }
                        items(externalApps, key = { "external:${it.app.packageName}" }) { item ->
                            StorageExternalAppRow(item, expandedExternalPackage == item.app.packageName,
                                enabled = providerAvailable, target = target,
                                onToggle = { expandedExternalPackage = if (expandedExternalPackage == item.app.packageName) null else item.app.packageName },
                                onLaunch = { handler -> launchProvider(handler.action.kind, handler) })
                        }
                    } else if (externalScanFailed) item {
                        Text("Could not discover file apps. The Android file picker remains available.", style = MaterialTheme.typography.bodySmall)
                    } else if (externalScanComplete) item {
                        Text("No compatible file apps found. The Android file picker remains available.", style = MaterialTheme.typography.bodySmall)
                    } else item {
                        Text("Discovering compatible file apps…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    val browseContent: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            StoragePickerNavigationBar(
                navigation = navigation,
                currentPath = state.currentPath,
                showHidden = state.showHidden,
                refreshing = state.catalogRefreshing,
                onNavigate = { navigate(it) },
                onEnterPath = { openManualPath() },
                onToggleHidden = { onEvent(BkxHomeEvent.ToggleFilesystemHidden) },
                canToggleHidden = StorageDirectoryViewPolicy.canToggleHidden(state),
                onOpenViewOptions = { showViewOptions = true },
                onRefreshLocations = { onEvent(BkxHomeEvent.RefreshStorageVolumes(state.requestId)) },
                favorite = favorite,
                onOpenFavorites = { locationsRequested = true; openLocationPage(StorageLocationPage.Saved) },
                onOpenRecent = { locationsRequested = true; openLocationPage(StorageLocationPage.Recent) },
                onFavorite = {
                    if (favorite.enabled) favorite.ref?.let { ref ->
                        if (favorite.pinned) onEvent(BkxHomeEvent.RemoveStorageFavorite(state.requestId, ref))
                        else pin()
                    }
                },
            )
            LazyColumn(
                state = browseScroll,
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("storage-picker-directory-list"),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                item {
                    StorageAccessPolicy.current(state)?.let { access ->
                        key(state.requestId, state.currentPath) { StorageAccessIndicator(access) }
                    }
                    storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (pendingRepair != null) {
                        Text("Replacing a favorite", style = MaterialTheme.typography.labelSmall)
                        OutlinedButton(onClick = { repairRef = null }) { Text("Cancel replacement") }
                    }
                    if (pendingRepair != null) TextButton(onClick = { pin() }, enabled = storageLibraryReady && currentRef != null) {
                        Text("Replace favorite with current folder")
                    }
                    if (state.listingCurrent && currentRef == null) Text("Favorite unavailable until a safe persistent folder identity is verified.", style = MaterialTheme.typography.bodySmall)
                    if (storageLibraryReady && currentRef != null && !favorite.pinned && storageLibrary.favorites.size == StorageLibrary.MAX_FAVORITES && pendingRepair == null) {
                        Text("Favorites are full. Remove a favorite before adding another.", style = MaterialTheme.typography.bodySmall)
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
                    if (state.listingCurrent && !state.volumeVerificationPending &&
                        !(state.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(state.currentPath))) {
                        if (viewOptions.customized || directoryView.more) {
                            Text(directoryView.summary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("storage-view-summary"))
                            if (viewOptions.customized) {
                                Text(buildList {
                                    if (query.isNotBlank()) add("Find: $query")
                                    if (viewOptions.filter != StorageKindFilter.All) add(viewOptions.filter.label)
                                    if (viewOptions.sort != StorageSort.Listing) add(viewOptions.sort.label + if (descending) " ↓" else " ↑")
                                    if (foldersFirst) add("Folders first")
                                }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                TextButton(onClick = { showViewOptions = true }) { Text("Edit search and sorting") }
                            }
                        }
                        if (directoryView.entries.isEmpty()) {
                            val message = when {
                                directoryView.more -> "No matching loaded entries. Load more to continue."
                                viewOptions.filtered -> "No entries match the current search or filter."
                                else -> "This folder is empty."
                            }
                            Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (state.listingCurrent && target.destination) state.selectionIssue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (state.listingCurrent) items(directoryView.entries, key = { "entry:${it.path}" }) { entry ->
                    StorageDirectoryEntryRow(entry, state, onNavigate = ::navigate,
                        onChoose = { onEvent(BkxHomeEvent.SelectFilesystemPath(it, false)) })
                }
                if (directoryView.more) item {
                    OutlinedButton(onClick = { onEvent(BkxHomeEvent.LoadMoreFilesystemEntries) }, modifier = Modifier.fillMaxWidth().testTag("storage-load-more")) { Text(if (viewOptions.filtered) "Load more entries to search" else "Load more entries") }
                }
            }
        }
    }
    Dialog(
        onDismissRequest = {
            if (locationPage != StorageLocationPage.Main) openLocationPage(StorageLocationPage.Main)
            else onEvent(BkxHomeEvent.CloseFilesystemBrowser)
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        StoragePickerLayout(
            title = title,
            locationsRequested = locationsRequested,
            onToggleLocations = { locationsRequested = !locationsRequested; openLocationPage(StorageLocationPage.Main) },
            onCancel = { onEvent(BkxHomeEvent.CloseFilesystemBrowser) },
            allowFolderSelection = target.allowCurrentFolder,
            canUseFolder = state.canUseCurrentFolder,
            onUseFolder = { onEvent(BkxHomeEvent.SelectFilesystemPath(state.currentPath, true)) },
            currentFolderLabel = state.currentPath.ifBlank { "Choose a storage location" },
            locations = locationsContent,
            browser = browseContent,
        )
    }
    if (showViewOptions) StorageDirectoryViewDialog(viewOptions, onDismiss = { showViewOptions = false }, onApply = { next ->
        query = next.query
        sortName = next.sort.name
        descending = next.descending
        foldersFirst = next.foldersFirst
        filterName = next.filter.name
        showViewOptions = false
    })
    if (confirmClearRecent) {
        AlertDialog(onDismissRequest = { confirmClearRecent = false }, title = { Text("Clear recent locations?") },
            text = { Text("This removes the private recent history only. Favorites, files and permissions are unchanged.") },
            confirmButton = { TextButton(onClick = {
                confirmClearRecent = false
                onEvent(BkxHomeEvent.ClearStorageVisits(state.requestId))
            }, modifier = Modifier.testTag("storage-confirm-clear-recent")) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClearRecent = false }) { Text("Cancel") } })
    }
    if (showManual) {
        AlertDialog(
            onDismissRequest = { showManual = false },
            title = { Text("Enter folder path") },
            text = {
                OutlinedTextField(value = manualPath, onValueChange = { manualPath = it },
                    label = { Text("Folder path") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("storage-picker-manual-path"))
            },
            confirmButton = {
                TextButton(onClick = { showManual = false; navigate(manualPath) },
                    enabled = StoragePickerPolicy.acceptsPath(target, manualPath, state.boundary),
                    modifier = Modifier.testTag("storage-picker-open-path")) { Text("Open folder") }
            },
            dismissButton = { TextButton(onClick = { showManual = false }) { Text("Cancel") } },
        )
    }
}
