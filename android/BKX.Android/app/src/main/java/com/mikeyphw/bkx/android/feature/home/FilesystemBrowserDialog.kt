package com.mikeyphw.bkx.android.feature.home

import android.app.Activity
import android.content.Intent
import com.mikeyphw.bkx.android.files.SafIntentFactory
import com.mikeyphw.bkx.android.files.AndroidExternalPicker
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.files.NativeBackupBatch
import com.mikeyphw.bkx.android.core.files.NativeBackupBatchPolicy
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.NativeSelectionBasket
import com.mikeyphw.bkx.android.core.files.PickerDisplayPreferences
import com.mikeyphw.bkx.android.core.files.PickerPreferenceStore
import com.mikeyphw.bkx.android.core.files.PickerRecoveryCodec
import com.mikeyphw.bkx.android.core.files.PickerInterruptedSession
import com.mikeyphw.bkx.android.core.files.PickerRecoveredSource
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import com.mikeyphw.bkx.android.core.files.StorageLocationKind
import com.mikeyphw.bkx.android.core.files.StorageHistoryRequest
import com.mikeyphw.bkx.android.core.files.StorageReferenceRecovery
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageCapability
import android.content.ClipData
import android.content.ClipboardManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    backupDraft: BackupPlanDraft? = null,
    pickerPreferences: PickerPreferenceStore? = null,
) {
    // Register both launchers even when the dialog is closed, so stale activity results can be
    // discarded by request identity rather than accidentally delivered to a newly opened picker.
    val context = LocalContext.current
    var pendingTree by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDocument by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDocumentTransient by rememberSaveable { mutableStateOf(false) }
    var grantRequest by rememberSaveable { mutableStateOf<String?>(null) }
    var grantIdentity by rememberSaveable { mutableStateOf<String?>(null) }
    var grantKind by rememberSaveable { mutableStateOf<String?>(null) }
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
    // Dedicated result channel: a repair must never reach the normal import/staging callback.
    val grantLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = grantRequest
        val ref = runCatching { StorageLocationRef(StorageLocationKind.valueOf(requireNotNull(grantKind)), requireNotNull(grantIdentity)) }.getOrNull()
        grantRequest = null; grantIdentity = null; grantKind = null
        if (id != null && ref != null && result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val kind = StorageReferenceRecovery.providerKind(ref)
            val clip = data?.clipData
            if (data != null && kind != null && (clip == null || (clip.itemCount == 1 && clip.getItemAt(0).uri != null))) {
                val uris = listOfNotNull(data.data?.toString(), clip?.getItemAt(0)?.uri?.toString()).distinct()
                onEvent(BkxHomeEvent.ReauthorizeStorageLocation(id, ref, kind, uris, data.flags))
            } else onEvent(BkxHomeEvent.StorageReferenceRecoveryError(id))
        }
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
    var manualPath by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf(state.currentPath) } }
    var locationsRequested by key(state.requestId) { rememberSaveable { mutableStateOf(state.currentPath.isBlank()) } }
    var showManual by key(state.requestId) { rememberSaveable { mutableStateOf(false) } }
    var locationPageName by key(state.requestId) { rememberSaveable { mutableStateOf(StorageLocationPage.Main.name) } }
    val locationPage = StorageLocationPage.entries.firstOrNull { it.name == locationPageName } ?: StorageLocationPage.Main
    fun openLocationPage(page: StorageLocationPage) { locationPageName = page.name }
    var repairRef by remember(state.requestId) { mutableStateOf<StorageLocationRef?>(null) }
    var replacementCandidate by remember(state.requestId) { mutableStateOf<StorageLocationRef?>(null) }
    var diagnosticCopyResult by remember(state.requestId) { mutableStateOf<String?>(null) }
    val pendingRepair = repairRef?.takeIf { it in storageLibrary.favorites }
    val currentRef = StorageSavedUiPolicy.currentRef(state)
    val favorite = StorageSavedUiPolicy.favorite(state, storageLibrary, storageLibraryReady, pendingRepair != null)
    var confirmClearRecent by remember(state.requestId) { mutableStateOf(false) }
    fun pin(providerUri: String? = null) {
        val candidate = if (providerUri == null) currentRef else {
            val choice = state.choices.singleOrNull { it.enabled && it.path == providerUri } ?: return
            val kind = when (choice.endpoint) {
                is com.mikeyphw.bkx.android.core.files.StorageEndpoint.SafTree -> PickerProviderKind.Tree
                is com.mikeyphw.bkx.android.core.files.StorageEndpoint.SafDocument -> PickerProviderKind.Document
                else -> return
            }
            // The ViewModel checks the actual OS-owned permission again at confirmation.
            StorageLibraryPolicy.provider(providerUri, kind, persistedRead = true)
        } ?: return
        if (pendingRepair != null) {
            if (candidate != pendingRepair) replacementCandidate = candidate
        } else onEvent(BkxHomeEvent.PinStorageLocation(state.requestId, providerUri, expectedRef = candidate))
    }
    fun cancelReplacement() { repairRef = null; replacementCandidate = null }
    LaunchedEffect(storageLibrary.favorites, repairRef) {
        if (repairRef != null && repairRef !in storageLibrary.favorites) cancelReplacement()
    }
    val draftKey = remember(backupDraft) { backupDraft?.let { PickerRecoveryCodec.draftKey(it.fingerprint()) } }
    // No provider URI, outstanding activity result, listing token or verification status is persisted.
    val initialRecovery = remember(state.requestId, target, draftKey, pickerPreferences) {
        if (target == FilesystemSelectionTarget.BackupSource && backupDraft != null) pickerPreferences?.interrupted() else null
    }
    var recoveryOffer by remember(state.requestId, target, draftKey) { mutableStateOf(initialRecovery) }
    var batchMode by remember(state.requestId, target, draftKey) { mutableStateOf(false) }
    var batchEntries by remember(state.requestId, target, draftKey) { mutableStateOf<List<FilesystemBrowserEntry>>(emptyList()) }
    var showBasket by remember(state.requestId, target, draftKey) { mutableStateOf(false) }
    var bulkSelectionError by remember(state.requestId, target, draftKey) { mutableStateOf<String?>(null) }
    var recoveryError by remember(state.requestId, target, draftKey) { mutableStateOf<String?>(null) }
    fun clearBatch() {
        pickerPreferences?.clearInterrupted(state.requestId)
        batchMode = false; batchEntries = emptyList(); showBasket = false; bulkSelectionError = null; recoveryError = null
    }
    val providerIdle = !providerBusy && pendingTree == null && pendingDocument == null && grantRequest == null
    val providerAvailable = providerIdle && !batchMode && !state.basketVerificationPending
    fun reauthorize(ref: StorageLocationRef) {
        if (!providerAvailable || !storageLibraryReady || state.catalogRefreshing || state.volumeVerificationPending ||
            !StorageReferenceRecovery.contains(storageLibrary, ref)) return
        val status = StorageLibraryPolicy.resolve(ref, target, state.storageLibraryCatalog, state.boundary, false).status
        if (!StorageReferenceRecovery.canReauthorize(ref, target, status)) return
        val kind = StorageReferenceRecovery.providerKind(ref) ?: return
        try {
            val intent = when (kind) {
                PickerProviderKind.Tree -> SafIntentFactory.openTree(write = target.destination)
                PickerProviderKind.Document -> SafIntentFactory.openDocument(multiple = false)
            }
            grantRequest = state.requestId; grantIdentity = ref.identity; grantKind = ref.kind.name
            grantLauncher.launch(intent)
        } catch (_: Exception) {
            grantRequest = null; grantIdentity = null; grantKind = null
            onEvent(BkxHomeEvent.StorageReferenceRecoveryError(state.requestId))
        }
    }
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
    val history = state.navigationHistory
    val historyEnabled = providerIdle && pendingRepair == null && !state.catalogRefreshing &&
        !state.volumeVerificationPending && !state.basketVerificationPending
    val historyBack = history.back(state).takeIf { historyEnabled }
    val historyForward = history.forward(state).takeIf { historyEnabled }
    var showHistory by remember(state.requestId) { mutableStateOf(false) }
    fun navigateHistory(request: StorageHistoryRequest) {
        if (!historyEnabled || !history.admits(state, request)) return
        showHistory = false
        locationsRequested = false
        openLocationPage(StorageLocationPage.Main)
        onEvent(BkxHomeEvent.NavigateFilesystemHistory(request))
    }
    fun launchProvider(kind: PickerProviderKind, external: ExternalPickerHandler? = null) {
        if (!providerAvailable || pendingRepair != null || kind !in StoragePickerPolicy.providerKinds(target)) return
        val id = state.requestId
        try {
            val intent = if (external != null) {
                require(external.action.kind == kind)
                AndroidExternalPicker.launchIntent(context, target, external)
            } else when (kind) {
                PickerProviderKind.Tree -> SafIntentFactory.openTree(write = target.destination)
                PickerProviderKind.Document -> SafIntentFactory.openDocument(multiple = StoragePickerPolicy.allowsMultipleProviderDocuments(target, kind))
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
    val display = remember(state.requestId, target, pickerPreferences) { pickerPreferences?.display(target.name) ?: PickerDisplayPreferences() }
    var sortName by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.sort) } }
    var descending by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.descending) } }
    var foldersFirst by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.foldersFirst) } }
    var filterName by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.filter) } }
    var layoutName by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.layout) } }
    var thumbnails by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.thumbnails) } }
    var metadata by key(state.requestId, target) { rememberSaveable { mutableStateOf(display.metadata) } }
    // Search text is directory-local; it never becomes a durable display preference.
    var query by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf("") } }
    var inlineQuery by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf(query) } }
    var extensions by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf("") } }
    var sizeFilterName by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf(StorageSizeFilter.Any.name) } }
    var ageFilterName by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf(StorageAgeFilter.Any.name) } }
    var ageAnchor by key(state.requestId, state.currentPath) { rememberSaveable { mutableStateOf(0L) } }
    val queryPending = inlineQuery != query
    LaunchedEffect(state.requestId, state.currentPath, inlineQuery, query) {
        if (queryPending) { delay(250); query = inlineQuery }
    }
    fun clearSearch() {
        inlineQuery = ""; query = ""; extensions = ""; sizeFilterName = StorageSizeFilter.Any.name
        ageFilterName = StorageAgeFilter.Any.name; ageAnchor = 0L
    }
    var showViewOptions by remember(state.requestId, state.currentPath) { mutableStateOf(false) }
    val viewOptions = StorageViewOptions(query, StorageSort.entries.firstOrNull { it.name == sortName } ?: StorageSort.Listing,
        descending, foldersFirst, StorageKindFilter.entries.firstOrNull { it.name == filterName } ?: StorageKindFilter.All,
        StorageLayout.entries.firstOrNull { it.name == layoutName } ?: StorageLayout.List, thumbnails, metadata,
        StorageAdvancedFilter(extensions, StorageSizeFilter.entries.firstOrNull { it.name == sizeFilterName } ?: StorageSizeFilter.Any,
            StorageAgeFilter.entries.firstOrNull { it.name == ageFilterName } ?: StorageAgeFilter.Any, ageAnchor))
    val listingOptions = viewOptions.listingOptions()
    fun persistDisplay() { pickerPreferences?.setDisplay(target.name, PickerDisplayPreferences(sortName, descending, foldersFirst, filterName, layoutName, thumbnails, metadata)) }
    val showCurrentEntries = StorageListingStatusPolicy.canShowEntries(state)
    // Pause is bound to this folder, visibility and view configuration. Applying new options or
    // navigating starts a new scan, never reviving a cancelled page for an older listing.
    var scanPaused by remember(state.requestId, state.currentPath, state.showHidden, listingOptions) { mutableStateOf(false) }
    val autoPage = StorageDirectoryViewPolicy.automaticPage(state, viewOptions, scanPaused || queryPending || state.basketVerificationPending)
    val scanning = autoPage != null || (viewOptions.requiresCompleteListing && !scanPaused && state.loading &&
        state.listingTotal != null && state.error == null && !state.volumeVerificationPending &&
        !(state.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(state.currentPath)))
    LaunchedEffect(autoPage) {
        if (autoPage != null) onEvent(BkxHomeEvent.LoadFilesystemPage(autoPage))
    }
    val needsProjection = showCurrentEntries && viewOptions.requiresCompleteListing && !scanning && !queryPending
    // A whole-folder sort can be large. Keep it off the UI dispatcher, and publish only into
    // the remembered state for this exact listing revision and view configuration.
    var projectedView by remember(state.requestId, state.currentPath, state.showHidden, state.listingRevision,
        state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning, queryPending) { mutableStateOf<StorageDirectoryView?>(null) }
    LaunchedEffect(state.requestId, state.currentPath, state.showHidden, state.listingRevision,
        state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning, queryPending) {
        if (needsProjection) projectedView = withContext(Dispatchers.Default) { StorageDirectoryViewPolicy.resolve(state, listingOptions) }
    }
    val projecting = needsProjection && projectedView == null
    val directoryView = if (queryPending) StorageDirectoryView(emptyList(), state.entries.size, state.nextOffset != null)
        else if (needsProjection) projectedView ?: StorageDirectoryView(emptyList(), state.entries.size, state.nextOffset != null)
        else remember(state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning) {
            StorageDirectoryViewPolicy.resolve(state, listingOptions, deferPartial = scanning)
        }
    val listingStatus = remember(state, directoryView, viewOptions) { StorageListingStatusPolicy.resolve(state, directoryView, viewOptions) }
    val resultsAvailable = listingStatus.showEntries && !scanning && !projecting && !queryPending
    val canBatch = pendingRepair == null && resultsAvailable && backupDraft != null && providerIdle && NativeBackupBatchPolicy.available(state) &&
        NativeBackupBatchPolicy.remaining(backupDraft) > 0
    val batchActive = batchMode && backupDraft != null && target == com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget.BackupSource
    val eligibleBatchEntries = remember(state, directoryView, canBatch, backupDraft) {
        if (canBatch && backupDraft != null) directoryView.entries.filterTo(mutableSetOf()) {
            NativeBackupBatchPolicy.eligible(state, backupDraft, it)
        } else emptySet()
    }
    val selectedKeys = remember(batchEntries) { batchEntries.mapTo(mutableSetOf()) { NativeSelectionBasket.identity(it.path) } }
    val batchRemaining = backupDraft?.let(NativeBackupBatchPolicy::remaining) ?: 0
    fun persistBasket(entries: List<FilesystemBrowserEntry>, directory: String, expectedOwner: String? = state.requestId): Boolean {
        val store = pickerPreferences ?: return true
        val binding = draftKey ?: return false
        if (entries.isEmpty()) { store.clearInterrupted(state.requestId); recoveryError = null; return true }
        val record = PickerInterruptedSession(state.requestId, binding, System.currentTimeMillis(), directory,
            entries.map { PickerRecoveredSource(it.path, it.kind == FilesystemEntryKind.Directory, it.sizeBytes, it.modifiedAtEpochMillis) })
        val saved = runCatching {
            require(NativeBackupBatchPolicy.recoveryPathAllowed(state, directory) && entries.all { NativeBackupBatchPolicy.recoveryPathAllowed(state, it.path) })
            store.saveInterrupted(record, expectedOwner)
        }.getOrDefault(false)
        // A failed new save must not leave a smaller, older basket silently recoverable.
        // An ownership transfer failure never erases the other request's record.
        if (!saved && expectedOwner == state.requestId) store.clearInterrupted(state.requestId)
        recoveryError = if (saved) null else "Selection is available now, but could not be saved for recovery."
        return saved
    }
    fun updateBasket(candidate: () -> List<FilesystemBrowserEntry>) {
        if (!batchActive || state.basketVerificationPending) return
        try {
            batchEntries = NativeSelectionBasket.requireDisjoint(candidate()) { it.path }
            bulkSelectionError = null
            // When reviewing from a non-native location retain the last safe browse hint.
            val directory = state.currentPath.takeIf { NativeBackupBatchPolicy.available(state) && NativeBackupBatchPolicy.recoveryPathAllowed(state, it) }
                ?: pickerPreferences?.interrupted()?.takeIf { it.owner == state.requestId }?.directory
                ?: batchEntries.firstOrNull()?.path?.substringBeforeLast('/')
                ?: state.currentPath
            persistBasket(batchEntries, directory)
        } catch (error: IllegalArgumentException) {
            bulkSelectionError = error.message ?: "Selection cannot be added."
        }
    }
    fun bulkSelect(invert: Boolean) = updateBasket {
        NativeSelectionBasket.bulk(batchEntries, directoryView.entries.filter { it in eligibleBatchEntries }, batchRemaining, invert) { it.path }
    }
    val offeredEntries = remember(recoveryOffer, state.target, state.open, state.catalogRefreshing,
        state.storageCatalog, state.volumeVerificationPending, state.basketVerificationPending, backupDraft) {
        val offer = recoveryOffer
        if (offer == null || backupDraft == null) null else runCatching {
            NativeBackupBatchPolicy.recoveryEntries(state, backupDraft, offer, System.currentTimeMillis())
        }.getOrNull()
    }
    fun resumeSelection() {
        val offer = recoveryOffer ?: return
        val draft = backupDraft ?: return
        if (!providerIdle || batchMode || pendingRepair != null || state.basketVerificationPending) return
        // Recheck at click time, including expiry, current draft and mount observations.
        val entries = runCatching { NativeBackupBatchPolicy.recoveryEntries(state, draft, offer, System.currentTimeMillis()) }.getOrElse {
            recoveryError = "This interrupted selection is no longer available. Discard it or reopen the picker."
            return
        }
        if (!persistBasket(entries, offer.directory, offer.owner)) return
        recoveryOffer = null
        batchEntries = entries
        batchMode = true
        showBasket = true
        // A new request must browse the recovered directory through the normal listing route.
        // Activity recreation keeps the ViewModel's live directory and in-flight listing.
        if (offer.owner != state.requestId) navigate(offer.directory)
        else if (state.currentPath.isBlank()) navigate(offer.directory)
        else locationsRequested = false
    }
    fun discardRecovery() {
        recoveryOffer?.let { pickerPreferences?.clearInterrupted(it.owner) }
        recoveryOffer = null
        recoveryError = null
    }
    // Activity recreation keeps the same live request. Reclaim its own basket without replaying
    // any operation; a new request (including process death) always requires the Resume action.
    LaunchedEffect(state.requestId, recoveryOffer, offeredEntries, providerIdle, pendingRepair) {
        if (recoveryOffer?.owner == state.requestId && offeredEntries != null && providerIdle && !batchMode && pendingRepair == null) resumeSelection()
    }
    // Remember the last successfully listed native folder, never a failed or pending route.
    LaunchedEffect(state.requestId, state.currentPath, state.listingRevision, batchActive, batchEntries, state.basketVerificationPending) {
        if (batchActive && batchEntries.isNotEmpty() && NativeBackupBatchPolicy.available(state) && NativeBackupBatchPolicy.recoveryPathAllowed(state, state.currentPath)) {
            val previous = pickerPreferences?.interrupted()?.takeIf { it.owner == state.requestId }
            if (previous != null && previous.directory != state.currentPath) persistBasket(batchEntries, state.currentPath)
        }
    }
    val recoveryControls: @Composable () -> Unit = {
        if (recoveryOffer != null && !batchActive) {
            Text(if (offeredEntries != null) "An interrupted selection can be recovered for review. Sources must be verified again."
                else "An interrupted selection is unavailable for this draft or storage route.", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = ::resumeSelection, enabled = offeredEntries != null && providerIdle && pendingRepair == null,
                    modifier = Modifier.weight(1f).testTag("storage-resume-selection")) { Text("Resume selection") }
                TextButton(onClick = ::discardRecovery, modifier = Modifier.weight(1f).testTag("storage-discard-selection")) { Text("Discard") }
            }
        }
        recoveryError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-recovery-error")) }
    }
    val canConfirmBatch = batchActive && resultsAvailable && providerIdle && !state.basketVerificationPending && backupDraft != null &&
        runCatching { NativeBackupBatchPolicy.prepareBasket(state, backupDraft, NativeBackupBatch(state.requestId, state.currentPath, state.showHidden, batchEntries)) }.isSuccess

    val browseMemory = remember(state.requestId) { StorageBrowseMemory() }
    val scrollOptions = viewOptions.copy(thumbnails = false, metadata = true)
    val browseKey = StorageSavedUiPolicy.browseKey(state, scrollOptions)
    val browseScroll = key(state.requestId, state.currentPath, state.showHidden, scrollOptions) { rememberLazyGridState() }
    val previewEnabled = thumbnails && resultsAvailable && providerIdle && pendingRepair == null &&
        !state.catalogRefreshing && !state.basketVerificationPending
    val thumbnailLoader = remember(state.requestId, state.currentPath, state.listingRevision, state.showHidden, previewEnabled) {
        if (previewEnabled) StorageThumbnailLoader() else null
    }
    DisposableEffect(thumbnailLoader) { onDispose { thumbnailLoader?.close() } }
    // Do not save the placeholder list while storage is refreshing or an old listing is invalid.
    LaunchedEffect(state.requestId, browseKey, resultsAvailable, state.catalogRefreshing, state.volumeVerificationPending, browseScroll) {
        val location = browseKey ?: return@LaunchedEffect
        if (!resultsAvailable || state.catalogRefreshing || state.volumeVerificationPending) return@LaunchedEffect
        browseMemory.read(location)?.let { saved ->
            // Index is an orientation hint, not a file identity or a selection. Clamp to available rows.
            val lastIndex = directoryView.entries.size + 1 +
                (if (state.isRemote && state.folderOnly && target.destination) 1 else 0) +
                (if (directoryView.more && !viewOptions.requiresCompleteListing) 1 else 0)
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
    val title = StorageSelectionUiPolicy.title(target, state.folderOnly)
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
                        if (locationsRequested) recoveryControls()
                        storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (pendingRepair != null) {
                            Text("Replacing: ${pendingRepair.displayName}")
                            Text("Browse to a new folder or choose a currently granted provider. Review the replacement before saving. No job will run.")
                            TextButton(onClick = ::cancelReplacement) { Text("Cancel replacement") }
                        }
                        if (state.catalogRefreshing) Text("Refreshing storage observations…", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("storage-locations-refreshing"))
                        if (providerBusy) Text("Checking Android selection…", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("storage-provider-busy"))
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
                                        if (kind != null && pendingRepair != null) pin(choice.path)
                                        else if (kind != null) onEvent(BkxHomeEvent.CompleteFilesystemProviderSelection(state.requestId, kind, choice.path))
                                        else navigate(choice.path)
                                    },
                                    onPin = if (item.provider != null) ({ pin(choice.path) }) else null,
                                    pinEnabled = storageLibraryReady && choice.enabled && providerAvailable && !state.catalogRefreshing,
                                    replacing = pendingRepair != null)
                            }
                        }
                    }
                    if (locationItems.isEmpty() && !state.catalogRefreshing) item {
                        Text("No eligible storage locations discovered. Enter a path or use an available Android picker.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (providerKinds.isNotEmpty()) {
                        item { StorageLocationSectionTitle("Other locations") }
                        providerKinds.forEach { kind ->
                            item(key = "android-picker:$kind") {
                                StorageLocationActionRow(
                                    if (kind == PickerProviderKind.Tree) "Android file picker · folder" else if (StoragePickerPolicy.allowsMultipleProviderDocuments(target, kind)) "Android file picker · files" else "Android file picker · file",
                                    StorageAccessPolicy.picker(target, if (kind == PickerProviderKind.Tree) ExternalPickerAction.OpenTree else ExternalPickerAction.OpenDocument).lines.joinToString("\n"),
                                    enabled = providerAvailable && pendingRepair == null, onClick = { launchProvider(kind) }, modifier = Modifier.testTag("storage-location-android:$kind"))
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
                        if (!storageLibraryReady) {
                            Text("Private location library is not loaded.")
                            TextButton(onClick = { onEvent(BkxHomeEvent.RefreshStorageReferences(state.requestId)) }, enabled = !state.catalogRefreshing) { Text("Reload saved locations") }
                        }
                        else if (favoritesPage && storageLibrary.favorites.isEmpty()) Text("No favorites yet. Use the star while browsing a folder, or pin a granted provider.")
                        else if (!favoritesPage && storageLibrary.recent.isEmpty()) Text("No recent locations.")
                        if (!favoritesPage && storageLibraryReady && storageLibrary.recent.isNotEmpty()) {
                            TextButton(onClick = { confirmClearRecent = true }, modifier = Modifier.testTag("storage-clear-recent")) { Text("Clear recent locations") }
                        }
                    }
                    if (storageLibraryReady && favoritesPage) items(storageLibrary.favorites, key = { "favorite:${it.kind}:${it.identity}" }) { ref ->
                        StorageSavedLocationRow(ref, state, providerAvailable, current = currentRef == ref,
                            onOpen = {
                                if (pendingRepair != null && StorageReferenceRecovery.providerKind(ref) != null) pin(ref.identity)
                                else { locationsRequested = false; openLocationPage(StorageLocationPage.Main); onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, ref)) }
                            },
                            onRemove = { onEvent(BkxHomeEvent.RemoveStorageFavorite(state.requestId, ref)) },
                            onRepair = { replacementCandidate = null; repairRef = ref; openLocationPage(StorageLocationPage.Main) },
                            onCheckAgain = { onEvent(BkxHomeEvent.RefreshStorageReferences(state.requestId)) },
                            onReauthorize = { reauthorize(ref) })
                    }
                    if (storageLibraryReady && !favoritesPage) items(storageLibrary.recent, key = { "recent:${it.ref.kind}:${it.ref.identity}" }) { visit ->
                        StorageSavedLocationRow(visit.ref, state, providerAvailable, current = currentRef == visit.ref, visitedAt = visit.at,
                            onOpen = {
                                if (pendingRepair != null && StorageReferenceRecovery.providerKind(visit.ref) != null) pin(visit.ref.identity)
                                else { locationsRequested = false; openLocationPage(StorageLocationPage.Main); onEvent(BkxHomeEvent.OpenStorageLocation(state.requestId, visit.ref)) }
                            },
                            onRemove = { onEvent(BkxHomeEvent.ForgetStorageVisit(state.requestId, visit.ref)) },
                            onCheckAgain = { onEvent(BkxHomeEvent.RefreshStorageReferences(state.requestId)) },
                            onReauthorize = { reauthorize(visit.ref) })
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
                                enabled = providerAvailable && pendingRepair == null, target = target,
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
                onBack = historyBack?.let { request -> { navigateHistory(request) } },
                onForward = historyForward?.let { request -> { navigateHistory(request) } },
                onOpenHistory = { showHistory = true },
                historyEnabled = historyEnabled,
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
            if (state.currentPath.isNotBlank()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(value = inlineQuery, onValueChange = { inlineQuery = it.take(256) },
                        label = { Text("Find in this folder") }, singleLine = true, enabled = !state.basketVerificationPending,
                        modifier = Modifier.weight(1f).testTag("storage-inline-search"))
                    TextButton(onClick = { showViewOptions = true }, enabled = !state.basketVerificationPending,
                        modifier = Modifier.testTag("storage-inline-filters")) { Text("Filters") }
                }
                if (inlineQuery.isNotBlank() || viewOptions.filtered) TextButton(onClick = {
                    clearSearch(); filterName = StorageKindFilter.All.name; persistDisplay()
                }, enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-inline-clear")) { Text("Clear search and filters") }
                if (queryPending) Text("Updating search…", modifier = Modifier.testTag("storage-inline-pending"), style = MaterialTheme.typography.bodySmall)
            }
            LazyVerticalGrid(
                columns = when (viewOptions.layout) {
                    StorageLayout.List -> GridCells.Fixed(1)
                    StorageLayout.Grid -> GridCells.Adaptive(128.dp)
                    StorageLayout.LargeGrid -> GridCells.Adaptive(192.dp)
                },
                state = browseScroll,
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("storage-picker-directory-list"),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                item(key = "directory-controls", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth()) {
                        StorageAccessPolicy.current(state)?.let { access ->
                            key(state.requestId, state.currentPath) { StorageAccessIndicator(access) }
                        }
                        if (!locationsRequested) recoveryControls()
                        if (batchActive) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${batchEntries.size} selected · ${(batchRemaining - batchEntries.size).coerceAtLeast(0)} remaining", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = { showBasket = true }, enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-basket-review")) { Text("Review") }
                            }
                            Text("Select files or folder checkboxes. Tap a folder name to open it. A selected folder is one backup source.", style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { bulkSelect(false) }, enabled = canBatch && eligibleBatchEntries.isNotEmpty(), modifier = Modifier.weight(1f).testTag("storage-batch-select-visible")) { Text("Select visible") }
                                TextButton(onClick = { bulkSelect(true) }, enabled = canBatch && eligibleBatchEntries.isNotEmpty(), modifier = Modifier.weight(1f).testTag("storage-batch-invert-visible")) { Text("Invert visible") }
                            }
                            Text(if (directoryView.more) "Bulk actions affect eligible loaded results only; more pages are available." else "Bulk actions affect eligible displayed results only; other folders stay selected.", style = MaterialTheme.typography.bodySmall)
                            bulkSelectionError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-batch-bulk-error")) }
                            if (state.basketVerificationPending) {
                                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text("Verifying selected sources…", modifier = Modifier.testTag("storage-basket-verifying"))
                            }
                            state.basketValidationError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-basket-error")) }
                        } else if (canBatch && eligibleBatchEntries.isNotEmpty() && recoveryOffer == null) {
                            TextButton(onClick = { batchMode = true }, modifier = Modifier.testTag("storage-batch-start")) { Text("Select files and folders") }
                        }
                        storageLibraryError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (pendingRepair != null) {
                            Text("Replacing: ${pendingRepair.displayName}", style = MaterialTheme.typography.labelSmall)
                            Text("Browse and review a replacement folder; normal source selection is paused.", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = ::cancelReplacement) { Text("Cancel replacement") }
                        }
                        if (pendingRepair != null) TextButton(onClick = { pin() }, enabled = storageLibraryReady && currentRef != null && currentRef != pendingRepair && providerAvailable) {
                            Text("Replace favorite with current folder")
                        }
                        if (state.listingCurrent && currentRef == null) Text("Favorite unavailable until a safe persistent folder identity is verified.", style = MaterialTheme.typography.bodySmall)
                        if (storageLibraryReady && currentRef != null && !favorite.pinned && storageLibrary.favorites.size == StorageLibrary.MAX_FAVORITES && pendingRepair == null) {
                            Text("Favorites are full. Remove a favorite before adding another.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (state.isRemote && state.folderOnly && target.destination) item(key = "new-folder", span = { GridItemSpan(maxLineSpan) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = newFolderName, onValueChange = { newFolderName = it }, label = { Text("New folder name") }, singleLine = true, enabled = resultsAvailable, modifier = Modifier.fillMaxWidth())
                        OutlinedButton(onClick = { onEvent(BkxHomeEvent.CreateFilesystemFolder(newFolderName)) }, enabled = newFolderName.trim().isNotEmpty() && resultsAvailable, modifier = Modifier.fillMaxWidth()) { Text("Create folder here") }
                    }
                }
                item(key = "directory-status", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth()) {
                        if (scanning) {
                            Text("Loading the whole folder", style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.testTag("storage-full-scan"))
                            androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("${state.entries.size} entries loaded · Search and ordering will finish after the last page.",
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { scanPaused = true }, modifier = Modifier.testTag("storage-pause-scan")) { Text("Pause after current page") }
                        }
                        if (projecting) {
                            Text("Preparing search and ordering", style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.testTag("storage-full-projection"))
                            androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        if (!scanning && !projecting && !queryPending) StorageListingStatusPanel(listingStatus) { action ->
                            when (action) {
                                StorageListingAction.None -> Unit
                                StorageListingAction.ChooseLocation -> {
                                    locationsRequested = true
                                    openLocationPage(StorageLocationPage.Main)
                                }
                                StorageListingAction.RetryListing -> navigate(state.currentPath)
                                StorageListingAction.RefreshLocations -> {
                                    locationsRequested = true
                                    openLocationPage(StorageLocationPage.Main)
                                    onEvent(BkxHomeEvent.RefreshStorageVolumes(state.requestId))
                                }
                                StorageListingAction.ClearFilter -> {
                                    clearSearch()
                                    filterName = StorageKindFilter.All.name
                                    persistDisplay()
                                }
                            }
                        }
                        if (resultsAvailable) {
                            if (viewOptions.requiresCompleteListing && directoryView.more) {
                                Text("Incomplete results · Ordering may change after more entries are loaded.", style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.testTag("storage-incomplete-results"))
                                TextButton(onClick = { scanPaused = false }, modifier = Modifier.testTag("storage-resume-scan")) { Text("Resume loading all entries") }
                            }
                            if (viewOptions.customized || directoryView.more) {
                                Text(directoryView.summary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("storage-view-summary"))
                                if (viewOptions.customized) {
                                    Text(buildList {
                                        if (query.isNotBlank()) add("Find: $query")
                                        if (viewOptions.filter != StorageKindFilter.All) add(viewOptions.filter.label)
                                        addAll(viewOptions.advanced.summary())
                                        if (viewOptions.sort != StorageSort.Listing) add(viewOptions.sort.label + if (descending) " ↓" else " ↑")
                                        if (foldersFirst) add("Folders first")
                                    }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    TextButton(onClick = { showViewOptions = true }) { Text("Edit view options") }
                                }
                            }
                        }
                        if (resultsAvailable && target.destination) state.selectionIssue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
                if (resultsAvailable) itemsIndexed(directoryView.entries, key = { index, entry ->
                    if (state.uniqueEntry(entry.path) != null) "entry:${entry.path}" else "ambiguous:$index:${entry.path}"
                }) { _, entry ->
                    StorageDirectoryEntryRow(entry, state, onNavigate = ::navigate,
                        onChoose = { if (pendingRepair == null) onEvent(BkxHomeEvent.SelectFilesystemPath(it, false)) },
                        selectionEnabled = pendingRepair == null,
                        layout = viewOptions.layout,
                        showMetadata = viewOptions.metadata,
                        thumbnailLoader = thumbnailLoader,
                        batchMode = batchActive,
                        batchEligible = !state.basketVerificationPending && (NativeSelectionBasket.identity(entry.path) in selectedKeys ||
                            (entry in eligibleBatchEntries && batchEntries.size < batchRemaining)),
                        checked = NativeSelectionBasket.identity(entry.path) in selectedKeys,
                        onToggle = {
                            if (batchActive && !state.basketVerificationPending && (entry in eligibleBatchEntries || NativeSelectionBasket.identity(entry.path) in selectedKeys)) {
                                updateBasket { NativeSelectionBasket.toggle(batchEntries, entry, batchRemaining) { it.path } }
                            }
                        })
                }
                if (resultsAvailable && directoryView.more && !viewOptions.requiresCompleteListing) item(key = "directory-more", span = { GridItemSpan(maxLineSpan) }) {
                    OutlinedButton(onClick = { state.nextPageRequest()?.let { onEvent(BkxHomeEvent.LoadFilesystemPage(it)) } },
                        enabled = !state.basketVerificationPending && state.nextPageRequest() != null, modifier = Modifier.fillMaxWidth().testTag("storage-load-more")) { Text("Load more entries") }
                }
            }
        }
    }
    Dialog(
        onDismissRequest = {
            if (state.basketVerificationPending) { clearBatch(); onEvent(BkxHomeEvent.CloseFilesystemBrowser) }
            else if (locationPage != StorageLocationPage.Main) openLocationPage(StorageLocationPage.Main)
            else if (locationsRequested && state.currentPath.isNotBlank()) locationsRequested = false
            else if (historyBack != null) navigateHistory(historyBack)
            else if (batchActive) clearBatch()
            else { clearBatch(); onEvent(BkxHomeEvent.CloseFilesystemBrowser) }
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
            onCancel = { if (batchActive && !state.basketVerificationPending) clearBatch() else { clearBatch(); onEvent(BkxHomeEvent.CloseFilesystemBrowser) } },
            allowFolderSelection = target.allowCurrentFolder,
            canUseFolder = pendingRepair == null && resultsAvailable && !batchActive && !state.basketVerificationPending && state.canUseCurrentFolder,
            onUseFolder = { if (pendingRepair == null) onEvent(BkxHomeEvent.SelectFilesystemPath(state.currentPath, true)) },
            currentFolderLabel = state.currentPath.ifBlank { "Choose a storage location" },
            locations = locationsContent,
            browser = browseContent,
            folderActionLabel = StorageSelectionUiPolicy.folderAction(target),
            batchMode = batchActive,
            batchCount = batchEntries.size,
            canConfirmBatch = canConfirmBatch,
            onConfirmBatch = {
                if (canConfirmBatch) onEvent(BkxHomeEvent.SelectNativeBackupBatch(NativeBackupBatch(
                    state.requestId, state.currentPath, state.showHidden, batchEntries.toList())))
            },
        )
    }
    if (showHistory) AlertDialog(
        onDismissRequest = { showHistory = false },
        title = { Text("Navigation history") },
        text = {
            if (history.entries.isEmpty()) Text("No folders visited in this picker.")
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("storage-navigation-history")) {
                items(history.entries.size) { index ->
                    val ref = history.entries[index]
                    val request = history.request(state, index)
                    val active = index == history.cursor
                    TextButton(onClick = { request?.let(::navigateHistory) }, enabled = historyEnabled && request != null,
                        modifier = Modifier.fillMaxWidth().testTag("storage-history-entry-$index")) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(if (active) "Last confirmed folder" else if (index < history.cursor) "Previous folder" else "Next folder",
                                style = MaterialTheme.typography.labelMedium)
                            Text(ref.displayName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showHistory = false }) { Text("Close") } },
    )
    val candidate = replacementCandidate
    if (candidate != null && pendingRepair != null) AlertDialog(
        onDismissRequest = { replacementCandidate = null },
        title = { Text("Replace favorite?") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Old: ${pendingRepair.displayName}")
            Text("New: ${candidate.displayName}")
            Text("Only the favorite will be replaced. Saved job definitions and existing permissions will not be rewritten or revoked.")
        } },
        confirmButton = { TextButton(onClick = {
            val providerUri = candidate.identity.takeIf { StorageReferenceRecovery.providerKind(candidate) != null }
            onEvent(BkxHomeEvent.PinStorageLocation(state.requestId, providerUri, pendingRepair, candidate))
            replacementCandidate = null
        }, enabled = providerAvailable && storageLibraryReady && !state.catalogRefreshing && !state.volumeVerificationPending &&
            (StorageReferenceRecovery.providerKind(candidate) != null || currentRef == candidate),
            modifier = Modifier.testTag("storage-confirm-replacement")) { Text("Replace") } },
        dismissButton = { TextButton(onClick = { replacementCandidate = null }) { Text("Cancel") } },
    )
    if (showBasket && batchActive) AlertDialog(
        onDismissRequest = { showBasket = false },
        title = { Text("Selected sources (${batchEntries.size})") },
        text = {
            Column {
                if (batchEntries.isEmpty()) Text("No sources selected.")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("storage-basket-list")) {
                    items(batchEntries, key = { NativeSelectionBasket.identity(it.path) }) { selected ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(selected.name, style = MaterialTheme.typography.bodyMedium)
                                Text("${if (selected.kind == com.mikeyphw.bkx.android.core.files.FilesystemEntryKind.Directory) "Folder" else "File"} · ${selected.path}", style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { updateBasket { NativeSelectionBasket.remove(batchEntries, selected) { it.path } } }, enabled = !state.basketVerificationPending,
                                modifier = Modifier.testTag("storage-basket-remove:${selected.path}")) { Text("Remove") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showBasket = false }) { Text("Done") } },
        dismissButton = { TextButton(onClick = { updateBasket { emptyList() } }, enabled = batchEntries.isNotEmpty() && !state.basketVerificationPending) { Text("Clear all") } },
    )
    if (showViewOptions) StorageDirectoryViewDialog(viewOptions.copy(query = inlineQuery), onDismiss = { showViewOptions = false }, onApply = { next ->
        if (next.listingOptions() != listingOptions) scanPaused = false
        query = next.query
        inlineQuery = next.query
        extensions = next.advanced.extensions
        sizeFilterName = next.advanced.size.name
        ageFilterName = next.advanced.age.name
        ageAnchor = next.advanced.anchorMillis
        sortName = next.sort.name
        descending = next.descending
        foldersFirst = next.foldersFirst
        filterName = next.filter.name
        layoutName = next.layout.name
        thumbnails = next.thumbnails
        metadata = next.metadata
        persistDisplay()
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
