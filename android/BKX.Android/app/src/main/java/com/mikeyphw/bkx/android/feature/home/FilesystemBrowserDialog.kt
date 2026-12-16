package com.mikeyphw.bkx.android.feature.home

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected

import com.mikeyphw.bkx.android.R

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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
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
import com.mikeyphw.bkx.android.core.files.FilesystemPaginationPolicy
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
import kotlinx.coroutines.ensureActive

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
    val copy = storageText()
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
            onEvent(BkxHomeEvent.FilesystemPickerError(id, copy.get(R.string.bkx_picker_android_returned_no_selection_d8e70dc)))
            return
        }
        val clip = data.clipData
        if ((clip?.itemCount ?: 0) > MAX_BACKUP_SOURCES) {
            onEvent(BkxHomeEvent.FilesystemPickerError(id, copy.get(R.string.bkx_picker_too_many_documents_selected_c8ca753)))
            return
        }
        val uris = buildList {
            data.data?.let { add(it.toString()) }
            if (clip != null) for (index in 0 until clip.itemCount) {
                val uri = clip.getItemAt(index).uri
                if (uri == null) {
                    onEvent(BkxHomeEvent.FilesystemPickerError(id, copy.get(R.string.bkx_picker_android_returned_an_invalid_document_selection_a898b0b)))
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
            onEvent(BkxHomeEvent.FilesystemPickerError(id, if (external == null) copy.get(R.string.bkx_picker_android_could_not_open_the_document_picker_try_a_bc6ee6f) else copy.get(R.string.bkx_picker_the_selected_file_app_could_not_be_opened_use_th_2abc32f)))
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
    val backendIndexed = state.indexedListing
    val managedProjection = backendIndexed || state.localProjectionCriteria != null || state.listingCurrent
    val desiredProjection = remember(listingOptions) { listingOptions.backendProjection() }
    val projectionInvalid = managedProjection && desiredProjection == null
    val projectionPending = managedProjection && desiredProjection != state.listingProjection
    LaunchedEffect(state.requestId, state.currentPath, state.showHidden, managedProjection, desiredProjection,
        state.listingProjection, state.listingCurrent, state.projectionLoading, state.projectionPaused, state.error,
        state.basketVerificationPending, state.volumeVerificationPending, state.catalogRefreshing, queryPending) {
        if (managedProjection && desiredProjection != null && projectionPending && !queryPending &&
            (state.listingCurrent || state.projectionLoading || state.projectionPaused || state.error != null) &&
            !state.basketVerificationPending && !state.volumeVerificationPending && !state.catalogRefreshing) {
            onEvent(BkxHomeEvent.SetFilesystemProjection(state.requestId, state.currentPath, state.showHidden, desiredProjection, listingOptions.criteria()))
        }
    }
    val showCurrentEntries = StorageListingStatusPolicy.canShowEntries(state)
    // Pause is bound to this folder, visibility and view configuration. Applying new options or
    // navigating starts a new scan, never reviving a cancelled page for an older listing.
    var scanPaused by remember(state.requestId, state.currentPath, state.showHidden, listingOptions) { mutableStateOf(false) }
    LaunchedEffect(scanPaused, state.loadingPage) {
        if (scanPaused) state.loadingPage?.let { onEvent(BkxHomeEvent.PauseFilesystemPage(it)) }
    }
    val autoPage = StorageDirectoryViewPolicy.automaticPage(state, viewOptions, scanPaused || queryPending || projectionPending || state.basketVerificationPending)
    val scanning = !backendIndexed && state.localProjectionCriteria == null && !projectionPending && !state.legacyWindowed && (autoPage != null || (viewOptions.requiresCompleteListing && !scanPaused && state.loading &&
        state.listingTotal != null && state.error == null && !state.volumeVerificationPending &&
        !(state.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(state.currentPath))))
    LaunchedEffect(autoPage) {
        if (autoPage != null) onEvent(BkxHomeEvent.LoadFilesystemPage(autoPage))
    }
    val needsProjection = !backendIndexed && state.localProjectionCriteria == null && !projectionPending && showCurrentEntries && viewOptions.requiresCompleteListing && !scanning && !queryPending
    // A whole-folder sort can be large. Keep it off the UI dispatcher, and publish only into
    // the remembered state for this exact listing revision and view configuration.
    var projectedView by remember(state.requestId, state.currentPath, state.showHidden, state.listingRevision,
        state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning, queryPending) { mutableStateOf<StorageDirectoryView?>(null) }
    LaunchedEffect(state.requestId, state.currentPath, state.showHidden, state.listingRevision,
        state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning, queryPending) {
        if (needsProjection) projectedView = withContext(Dispatchers.Default) { StorageDirectoryViewPolicy.resolve(state, listingOptions, checkActive = { ensureActive() }) }
    }
    val projecting = needsProjection && projectedView == null
    val directoryView = if (queryPending) StorageDirectoryView(emptyList(), state.entries.size, state.nextOffset != null)
        else if (needsProjection) projectedView ?: StorageDirectoryView(emptyList(), state.entries.size, state.nextOffset != null)
        else remember(state.entries, state.nextOffset, showCurrentEntries, listingOptions, scanning, state.listingVersion, state.listingProjection, state.listingTotal, state.windowStart, state.legacyWindowed, state.localProjectionComplete, state.projectionIncomplete) {
            StorageDirectoryViewPolicy.resolve(state, listingOptions, deferPartial = scanning)
        }
    val listingStatus = remember(state, directoryView, viewOptions) { StorageListingStatusPolicy.resolve(state, directoryView, viewOptions) }
    val resultsAvailable = !state.projectionIncomplete && listingStatus.showEntries && !scanning && !projecting && !queryPending && !projectionPending && !projectionInvalid
    val retainOrdinaryRows = !projectionPending && !viewOptions.requiresCompleteListing && !queryPending && state.loadingPage?.let {
        FilesystemPaginationPolicy.pauseContinuation(state, it, state.listingRevision) != null
    } == true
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
        recoveryError = if (saved) null else copy.get(R.string.bkx_picker_selection_is_available_now_but_could_not_be_save_02b6881)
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
            bulkSelectionError = error.message ?: copy.get(R.string.bkx_picker_selection_cannot_be_added_c528f93)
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
            recoveryError = copy.get(R.string.bkx_picker_this_interrupted_selection_is_no_longer_availabl_7eb454a)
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
            Text(if (offeredEntries != null) copy.get(R.string.bkx_picker_an_interrupted_selection_can_be_recovered_for_re_e0e9b39)
                else copy.get(R.string.bkx_picker_an_interrupted_selection_is_unavailable_for_this_7d5e943), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = ::resumeSelection, enabled = offeredEntries != null && providerIdle && pendingRepair == null,
                    modifier = Modifier.weight(1f).testTag("storage-resume-selection")) { Text(copy.get(R.string.bkx_picker_resume_selection_48e8560)) }
                TextButton(onClick = ::discardRecovery, modifier = Modifier.weight(1f).testTag("storage-discard-selection")) { Text(copy.get(R.string.bkx_picker_discard_eb1a70e)) }
            }
        }
        recoveryError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-recovery-error").semantics { liveRegion = LiveRegionMode.Polite }) }
    }
    val canConfirmBatch = batchActive && resultsAvailable && providerIdle && !state.basketVerificationPending && backupDraft != null &&
        runCatching { NativeBackupBatchPolicy.prepareBasket(state, backupDraft, NativeBackupBatch(state.requestId, state.currentPath, state.showHidden, batchEntries)) }.isSuccess

    val browseMemory = remember(state.requestId) { StorageBrowseMemory() }
    val scrollOptions = viewOptions.copy(thumbnails = false, metadata = true)
    val browseKey = StorageSavedUiPolicy.browseKey(state, scrollOptions)
    val browseScroll = key(state.requestId, state.currentPath, state.showHidden, scrollOptions, state.windowStart) { rememberLazyGridState() }
    // Ordinary browsing loads another page only when its footer is visible. The
    // existing manual action remains available for keyboard/accessibility users.
    val incrementalPage = state.nextPageRequest().takeIf { resultsAvailable && !viewOptions.requiresCompleteListing &&
        (!(backendIndexed || state.legacyWindowed) || state.windowPageCount < state.windowCapacity) &&
        !locationsRequested && providerIdle && pendingRepair == null && !state.basketVerificationPending }
    LaunchedEffect(incrementalPage, browseScroll) {
        if (incrementalPage != null) snapshotFlow { browseScroll.layoutInfo.visibleItemsInfo.any { it.key == "directory-more" } }
            .collect { visible -> if (visible) onEvent(BkxHomeEvent.LoadFilesystemPage(incrementalPage)) }
    }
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
                (if (directoryView.more && (backendIndexed || state.legacyWindowed || !viewOptions.requiresCompleteListing)) 1 else 0)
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
    val title = copy.fixed(StorageSelectionUiPolicy.title(target, state.folderOnly))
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
                        storageLibraryError?.let { Text(copy.error(it), color = MaterialTheme.colorScheme.error) }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (pendingRepair != null) {
                            Text(copy.get(R.string.bkx_picker_fmt_replacing, pendingRepair.displayName))
                            Text(copy.get(R.string.bkx_picker_browse_to_a_new_folder_or_choose_a_currently_gra_ecaee99))
                            TextButton(onClick = ::cancelReplacement) { Text(copy.get(R.string.bkx_picker_cancel_replacement_694ab4b)) }
                        }
                        if (state.catalogRefreshing) Text(copy.get(R.string.bkx_picker_refreshing_storage_observations_36b4814), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("storage-locations-refreshing"))
                        if (providerBusy) Text(copy.get(R.string.bkx_picker_checking_android_selection_47deab2), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("storage-provider-busy"))
                    }
                    item(key = "saved-shortcuts") {
                        StorageLocationSectionTitle(copy.get(R.string.bkx_picker_saved_locations_3a52bda))
                        StorageLocationActionRow(copy.get(R.string.bkx_picker_favorites_7a1f2a8), if (storageLibraryReady) copy.quantity(R.plurals.bkx_picker_plural_saved_count, storageLibrary.favorites.size) else copy.get(R.string.bkx_picker_library_not_loaded_792d448),
                            onClick = { openLocationPage(StorageLocationPage.Saved) }, modifier = Modifier.testTag("storage-location-saved"))
                        StorageLocationActionRow(copy.get(R.string.bkx_picker_recent_690dbe9), if (storageLibraryReady) copy.quantity(R.plurals.bkx_picker_plural_recent_count, storageLibrary.recent.size) else copy.get(R.string.bkx_picker_library_not_loaded_792d448),
                            onClick = { openLocationPage(StorageLocationPage.Recent) }, modifier = Modifier.testTag("storage-location-recent"))
                    }
                    StorageLocationSection.entries.forEach { section ->
                        val group = locationItems.filter { it.section == section }
                        if (group.isNotEmpty()) {
                            item(key = "section:${section.name}") {
                                StorageLocationSectionTitle(copy.fixed(section.title))
                                if (section == StorageLocationSection.Granted) Text(copy.get(R.string.bkx_picker_observed_permissions_are_rechecked_when_used_the_24fc6bf),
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
                        Text(copy.get(R.string.bkx_picker_no_eligible_storage_locations_discovered_enter_a_86823a1), style = MaterialTheme.typography.bodySmall)
                    }
                    if (providerKinds.isNotEmpty()) {
                        item { StorageLocationSectionTitle(copy.get(R.string.bkx_picker_other_locations_a18923b)) }
                        providerKinds.forEach { kind ->
                            item(key = "android-picker:$kind") {
                                StorageLocationActionRow(
                                    if (kind == PickerProviderKind.Tree) copy.get(R.string.bkx_picker_android_file_picker_folder_b1cb9a8) else if (StoragePickerPolicy.allowsMultipleProviderDocuments(target, kind)) copy.get(R.string.bkx_picker_android_file_picker_files_9d0f989) else copy.get(R.string.bkx_picker_android_file_picker_file_ef8082c),
                                    copy.accessLines(StorageAccessPolicy.picker(target, if (kind == PickerProviderKind.Tree) ExternalPickerAction.OpenTree else ExternalPickerAction.OpenDocument)),
                                    enabled = providerAvailable && pendingRepair == null, onClick = { launchProvider(kind) }, modifier = Modifier.testTag("storage-location-android:$kind"))
                            }
                        }
                        item {
                            StorageLocationActionRow(copy.get(R.string.bkx_picker_open_with_another_app_18ddb50), when { externalScanFailed -> copy.get(R.string.bkx_picker_discovery_unavailable_839198b); externalScanComplete -> copy.quantity(R.plurals.bkx_picker_plural_compatible_apps, externalApps.size); else -> copy.get(R.string.bkx_picker_discovering_compatible_file_apps_409557f) },
                                onClick = { openLocationPage(StorageLocationPage.External) }, modifier = Modifier.testTag("storage-location-external"))
                        }
                    }
                    item {
                        StorageLocationSectionTitle(copy.get(R.string.bkx_picker_tools_ea93d6a))
                        StorageLocationActionRow(copy.get(R.string.bkx_picker_enter_path_05f855b), null, onClick = { openManualPath() }, modifier = Modifier.testTag("storage-location-path"))
                        StorageLocationActionRow(copy.get(R.string.bkx_picker_diagnostics_268f14b), null, onClick = { openLocationPage(StorageLocationPage.Diagnostics) }, modifier = Modifier.testTag("storage-location-diagnostics"))
                    }
                }
                if (locationPage == StorageLocationPage.Saved || locationPage == StorageLocationPage.Recent) {
                    val favoritesPage = locationPage == StorageLocationPage.Saved
                    item(key = "saved-library-status") {
                        storageLibraryError?.let { Text(copy.error(it), color = MaterialTheme.colorScheme.error) }
                        if (!storageLibraryReady) {
                            Text(copy.get(R.string.bkx_picker_private_location_library_is_not_loaded_6001a4e))
                            TextButton(onClick = { onEvent(BkxHomeEvent.RefreshStorageReferences(state.requestId)) }, enabled = !state.catalogRefreshing) { Text(copy.get(R.string.bkx_picker_reload_saved_locations_dd91628)) }
                        }
                        else if (favoritesPage && storageLibrary.favorites.isEmpty()) Text(copy.get(R.string.bkx_picker_no_favorites_yet_use_the_star_while_browsing_a_f_7abec67))
                        else if (!favoritesPage && storageLibrary.recent.isEmpty()) Text(copy.get(R.string.bkx_picker_no_recent_locations_93a1a8e))
                        if (!favoritesPage && storageLibraryReady && storageLibrary.recent.isNotEmpty()) {
                            TextButton(onClick = { confirmClearRecent = true }, modifier = Modifier.testTag("storage-clear-recent")) { Text(copy.get(R.string.bkx_picker_clear_recent_locations_c524ff7)) }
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
                    Text(copy.get(R.string.bkx_picker_storage_diagnostics_fe15775), style = MaterialTheme.typography.titleSmall)
                    Text(copy.get(R.string.bkx_picker_capabilities_describe_current_observations_not_a_082f45b))
                    val report = if (!state.catalogRefreshing && !state.volumeVerificationPending && state.listingCurrent) {
                        state.currentVolume?.capabilities ?: state.storageCapabilities
                    } else null
                    if (report == null) Text(copy.get(R.string.bkx_picker_current_capability_observations_unavailable_3fad214), style = MaterialTheme.typography.bodySmall)
                    report?.let {
                        it.filesystemType?.let { type -> Text(copy.get(R.string.bkx_picker_fmt_filesystem, type)) }
                        it.freeBytes?.let { bytes -> Text(copy.get(R.string.bkx_picker_fmt_free_space, copy.bytes(bytes))) }
                        it.maxFileBytes?.let { bytes -> Text(copy.get(R.string.bkx_picker_fmt_max_file, copy.exactBytes(bytes))) }
                        listOf(StorageCapability.List, StorageCapability.Read, StorageCapability.Write, StorageCapability.Seek, StorageCapability.AtomicPublication).forEach { cap ->
                            Text(copy.get(R.string.bkx_picker_fmt_option_value, copy.capability(cap), copy.capabilityState(it[cap].state) + " · " + copy.fixed(it[cap].reason)), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(copy.get(R.string.bkx_picker_fmt_outcomes, operationStates.take(5).joinToString().ifBlank { copy.get(R.string.bkx_picker_fmt_none_recorded) }), style = MaterialTheme.typography.bodySmall)
                    Text(copy.get(R.string.bkx_picker_for_full_operation_details_and_recovery_use_acti_0e6f7b2), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        val reportText = StorageLibraryPolicy.diagnosticExport(storageLibrary, target, state.storageLibraryCatalog, state.boundary, state.catalogRefreshing, operationStates)
                        diagnosticCopyResult = try {
                            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: error(copy.get(R.string.bkx_picker_clipboard_unavailable_4ff69f6))
                            clipboard.setPrimaryClip(ClipData.newPlainText("BKX redacted diagnostics", reportText))
                            copy.get(R.string.bkx_picker_redacted_diagnostics_copied_61ef13c)
                        } catch (_: Exception) { copy.get(R.string.bkx_picker_could_not_copy_diagnostics_f1b70b4) }
                    }, enabled = storageLibraryReady) { Text(copy.get(R.string.bkx_picker_copy_redacted_diagnostics_bc75f78)) }
                    diagnosticCopyResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (locationPage == StorageLocationPage.External) {
                    item { state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) } }
                    if (externalApps.isNotEmpty()) {
                        item { StorageLocationSectionTitle(copy.get(R.string.bkx_picker_compatible_file_apps_6bd4c76)) }
                        items(externalApps, key = { "external:${it.app.packageName}" }) { item ->
                            StorageExternalAppRow(item, expandedExternalPackage == item.app.packageName,
                                enabled = providerAvailable && pendingRepair == null, target = target,
                                onToggle = { expandedExternalPackage = if (expandedExternalPackage == item.app.packageName) null else item.app.packageName },
                                onLaunch = { handler -> launchProvider(handler.action.kind, handler) })
                        }
                    } else if (externalScanFailed) item {
                        Text(copy.get(R.string.bkx_picker_could_not_discover_file_apps_the_android_file_pi_bb407c2), style = MaterialTheme.typography.bodySmall)
                    } else if (externalScanComplete) item {
                        Text(copy.get(R.string.bkx_picker_no_compatible_file_apps_found_the_android_file_p_cdfad23), style = MaterialTheme.typography.bodySmall)
                    } else item {
                        Text(copy.get(R.string.bkx_picker_discovering_compatible_file_apps_409557f), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    val browseContent: @Composable () -> Unit = {
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compactChrome = StoragePickerAdaptivePolicy.compactBrowseChrome(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale)
            Column(Modifier.fillMaxSize()) {
                StoragePickerNavigationBar(
                    navigation = navigation,
                    onBack = historyBack?.let { request -> { navigateHistory(request) } },
                    onForward = historyForward?.let { request -> { navigateHistory(request) } },
                    onOpenHistory = { showHistory = true },
                    historyEnabled = historyEnabled,
                    forceCompact = compactChrome,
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
                    val showClear = inlineQuery.isNotBlank() || viewOptions.filtered
                    val clearLabel = copy.get(R.string.bkx_picker_clear_search_and_filters_c44ecec)
                    val clearInlineFilters: () -> Unit = {
                        clearSearch(); filterName = StorageKindFilter.All.name; persistDisplay()
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(value = inlineQuery, onValueChange = { inlineQuery = it.take(256) },
                            label = { Text(copy.get(R.string.bkx_picker_find_in_this_folder_18374b8)) }, singleLine = true, enabled = !state.basketVerificationPending,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus(); keyboard?.hide() }),
                            modifier = Modifier.weight(1f).testTag("storage-inline-search"))
                        TextButton(onClick = { showViewOptions = true }, enabled = !state.basketVerificationPending,
                            modifier = Modifier.testTag("storage-inline-filters")) { Text(copy.get(R.string.bkx_picker_filters_546ebb8)) }
                        // In a short, wide pane, do not consume a second fixed row
                        // for Clear. The full action label remains accessible.
                        if (compactChrome && showClear) TextButton(onClick = clearInlineFilters,
                            enabled = !state.basketVerificationPending,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("storage-inline-clear")
                                .semantics { contentDescription = clearLabel }) { Text(copy.get(R.string.bkx_picker_clear_83b12c2)) }
                    }
                    if (!compactChrome && showClear) TextButton(onClick = clearInlineFilters,
                        enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-inline-clear")) { Text(clearLabel) }
                    if (!compactChrome && queryPending) Text(copy.get(R.string.bkx_picker_updating_search_353c859), modifier = Modifier.testTag("storage-inline-pending").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
                }
                LazyVerticalGrid(
                    columns = when (viewOptions.layout) {
                        StorageLayout.List -> GridCells.Fixed(1)
                        StorageLayout.Grid -> GridCells.Adaptive(StoragePickerAccessibilityPolicy.cellWidth(128f, LocalDensity.current.fontScale).dp)
                        StorageLayout.LargeGrid -> GridCells.Adaptive(StoragePickerAccessibilityPolicy.cellWidth(192f, LocalDensity.current.fontScale).dp)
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
                                    Text(copy.get(R.string.bkx_picker_fmt_count_remaining, copy.number(batchEntries.size), copy.number((batchRemaining - batchEntries.size).coerceAtLeast(0))), modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
                                    TextButton(onClick = { showBasket = true }, enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-basket-review")) { Text(copy.get(R.string.bkx_picker_review_aff0766)) }
                                }
                                Text(copy.get(R.string.bkx_picker_select_files_or_folder_checkboxes_tap_a_folder_n_2420d35), style = MaterialTheme.typography.bodySmall)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { bulkSelect(false) }, enabled = canBatch && eligibleBatchEntries.isNotEmpty(), modifier = Modifier.weight(1f).testTag("storage-batch-select-visible")) { Text(copy.get(R.string.bkx_picker_select_visible_70f5873)) }
                                    TextButton(onClick = { bulkSelect(true) }, enabled = canBatch && eligibleBatchEntries.isNotEmpty(), modifier = Modifier.weight(1f).testTag("storage-batch-invert-visible")) { Text(copy.get(R.string.bkx_picker_invert_visible_15b3985)) }
                                }
                                Text(if (directoryView.more || state.windowStart > 0) copy.get(R.string.bkx_picker_bulk_actions_affect_eligible_loaded_results_only_6af92a0) else copy.get(R.string.bkx_picker_bulk_actions_affect_eligible_displayed_results_o_2a79063), style = MaterialTheme.typography.bodySmall)
                                bulkSelectionError?.let { Text(copy.error(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-batch-bulk-error").semantics { liveRegion = LiveRegionMode.Polite }) }
                                if (state.basketVerificationPending) {
                                    androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(copy.get(R.string.bkx_picker_verifying_selected_sources_3d20a83), modifier = Modifier.testTag("storage-basket-verifying").semantics { liveRegion = LiveRegionMode.Polite })
                                }
                                state.basketValidationError?.let { Text(copy.error(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("storage-basket-error").semantics { liveRegion = LiveRegionMode.Polite }) }
                            } else if (canBatch && eligibleBatchEntries.isNotEmpty() && recoveryOffer == null) {
                                TextButton(onClick = { batchMode = true }, modifier = Modifier.testTag("storage-batch-start")) { Text(copy.get(R.string.bkx_picker_select_files_and_folders_d4cf489)) }
                            }
                            storageLibraryError?.let { Text(copy.error(it), color = MaterialTheme.colorScheme.error) }
                            if (pendingRepair != null) {
                                Text(copy.get(R.string.bkx_picker_fmt_replacing, pendingRepair.displayName), style = MaterialTheme.typography.labelSmall)
                                Text(copy.get(R.string.bkx_picker_browse_and_review_a_replacement_folder_normal_so_5559919), style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = ::cancelReplacement) { Text(copy.get(R.string.bkx_picker_cancel_replacement_694ab4b)) }
                            }
                            if (pendingRepair != null) TextButton(onClick = { pin() }, enabled = storageLibraryReady && currentRef != null && currentRef != pendingRepair && providerAvailable) {
                                Text(copy.get(R.string.bkx_picker_replace_favorite_with_current_folder_e421088))
                            }
                            if (state.listingCurrent && currentRef == null) Text(copy.get(R.string.bkx_picker_favorite_unavailable_until_a_safe_persistent_fol_41e02c4), style = MaterialTheme.typography.bodySmall)
                            if (storageLibraryReady && currentRef != null && !favorite.pinned && storageLibrary.favorites.size == StorageLibrary.MAX_FAVORITES && pendingRepair == null) {
                                Text(copy.get(R.string.bkx_picker_favorites_are_full_remove_a_favorite_before_addi_ff7b928), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (state.isRemote && state.folderOnly && target.destination) item(key = "new-folder", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(value = newFolderName, onValueChange = { newFolderName = it }, label = { Text(copy.get(R.string.bkx_picker_new_folder_name_489b9f7)) }, singleLine = true, enabled = resultsAvailable, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = { onEvent(BkxHomeEvent.CreateFilesystemFolder(newFolderName)) }, enabled = newFolderName.trim().isNotEmpty() && resultsAvailable, modifier = Modifier.fillMaxWidth()) { Text(copy.get(R.string.bkx_picker_create_folder_here_c9abb08)) }
                        }
                    }
                    item(key = "directory-status", span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.fillMaxWidth()) {
                            if (compactChrome && queryPending) Text(copy.get(R.string.bkx_picker_updating_search_353c859), modifier = Modifier.testTag("storage-inline-pending").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
                            if (scanning) {
                                Text(copy.get(R.string.bkx_picker_loading_the_whole_folder_ea7d3a0), style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.testTag("storage-full-scan").semantics { liveRegion = LiveRegionMode.Polite })
                                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(copy.get(R.string.bkx_picker_fmt_loaded_count, copy.number(state.entries.size)),
                                    style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { scanPaused = true; state.loadingPage?.let { onEvent(BkxHomeEvent.PauseFilesystemPage(it)) } }, modifier = Modifier.testTag("storage-pause-scan")) { Text(copy.get(R.string.bkx_picker_pause_after_current_page_ac6f9b3)) }
                            }
                            if (projectionInvalid) Text(copy.get(R.string.bkx_picker_invalid_projection), color = MaterialTheme.colorScheme.error)
                            if (state.projectionLoading || projecting || (projectionPending && !projectionInvalid && state.error == null)) {
                                Text(copy.get(R.string.bkx_picker_preparing_search_and_ordering_6982c84), style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.testTag("storage-full-projection").semantics { liveRegion = LiveRegionMode.Polite })
                                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            if (state.projectionLoading && state.loading) state.listingSnapshotId?.let { snapshot ->
                                TextButton(onClick = { onEvent(BkxHomeEvent.PauseFilesystemProjection(state.requestId, snapshot)) },
                                    modifier = Modifier.testTag("storage-pause-projection")) { Text(copy.get(R.string.bkx_picker_pause_after_current_page_ac6f9b3)) }
                            }
                            if (state.projectionPaused) state.listingSnapshotId?.let { snapshot ->
                                Text(copy.get(R.string.bkx_picker_projection_paused), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { onEvent(BkxHomeEvent.ResumeFilesystemProjection(state.requestId, snapshot)) },
                                    enabled = !projectionPending && !projectionInvalid && !queryPending, modifier = Modifier.testTag("storage-resume-projection")) {
                                    Text(copy.get(R.string.bkx_picker_resume_projection))
                                }
                            }
                            if (!state.projectionPaused && !scanning && !projecting && !queryPending && (!projectionPending || state.error != null)) StorageListingStatusPanel(listingStatus) { action ->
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
                                if (state.legacyWindowed) {
                                    Text(copy.get(R.string.bkx_picker_legacy_directory_limit),
                                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.testTag("storage-legacy-directory-limit").semantics { liveRegion = LiveRegionMode.Polite })
                                    if (state.windowStart > 0) TextButton(onClick = { navigate(state.currentPath) },
                                        enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-legacy-restart")) {
                                        Text(copy.get(R.string.bkx_picker_legacy_restart))
                                    }
                                } else if (!backendIndexed && viewOptions.requiresCompleteListing && directoryView.more) {
                                    Text(copy.get(R.string.bkx_picker_incomplete_results_ordering_may_change_after_mor_6cd5f04), style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.testTag("storage-incomplete-results"))
                                    TextButton(onClick = { scanPaused = false }, modifier = Modifier.testTag("storage-resume-scan")) { Text(copy.get(R.string.bkx_picker_resume_loading_all_entries_b915501)) }
                                }
                                if (backendIndexed && state.previousWindowRequest() != null) TextButton(
                                    onClick = { state.previousWindowRequest()?.let { onEvent(BkxHomeEvent.LoadFilesystemPage(it)) } },
                                    enabled = !state.basketVerificationPending, modifier = Modifier.testTag("storage-previous-window")) {
                                    Text(copy.get(R.string.bkx_picker_previous_window))
                                }
                                Text(copy.directorySummary(directoryView), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("storage-view-summary").semantics { liveRegion = LiveRegionMode.Polite })
                                if (viewOptions.customized) {
                                        Text(buildList {
                                            if (query.isNotBlank()) add(copy.get(R.string.bkx_picker_fmt_find, query))
                                            if (viewOptions.filter != StorageKindFilter.All) add(copy.fixed(viewOptions.filter.label))
                                            addAll(copy.advancedSummary(viewOptions.advanced))
                                            if (viewOptions.sort != StorageSort.Listing) add(copy.fixed(viewOptions.sort.label) + if (descending) " ↓" else " ↑")
                                            if (foldersFirst) add(copy.get(R.string.bkx_picker_folders_first_6f94fb6))
                                        }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    TextButton(onClick = { showViewOptions = true }) { Text(copy.get(R.string.bkx_picker_edit_view_options_89f0fa4)) }
                                }
                            }
                            if (resultsAvailable && target.destination) state.selectionIssue?.let { Text(copy.fixed(it), color = MaterialTheme.colorScheme.error) }
                        }
                    }
                    if (resultsAvailable || retainOrdinaryRows) itemsIndexed(if (retainOrdinaryRows) state.entries else directoryView.entries, key = { index, entry ->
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
                    if (resultsAvailable && directoryView.more && (backendIndexed || state.legacyWindowed || !viewOptions.requiresCompleteListing)) item(key = "directory-more", span = { GridItemSpan(maxLineSpan) }) {
                        OutlinedButton(onClick = { state.nextPageRequest()?.let { onEvent(BkxHomeEvent.LoadFilesystemPage(it)) } },
                            enabled = !state.basketVerificationPending && state.nextPageRequest() != null, modifier = Modifier.fillMaxWidth().testTag("storage-load-more")) { Text(copy.get(R.string.bkx_picker_load_more_entries_2c1c660)) }
                    }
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
            currentFolderLabel = state.currentPath.ifBlank { copy.get(R.string.bkx_picker_choose_a_storage_location_b969eca) },
            locations = locationsContent,
            browser = browseContent,
            folderActionLabel = copy.fixed(StorageSelectionUiPolicy.folderAction(target)),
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
        title = { Text(copy.get(R.string.bkx_picker_navigation_history_8ea697b)) },
        text = {
            if (history.entries.isEmpty()) Text(copy.get(R.string.bkx_picker_no_folders_visited_in_this_picker_0697bf2))
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("storage-navigation-history")) {
                items(history.entries.size) { index ->
                    val ref = history.entries[index]
                    val request = history.request(state, index)
                    val active = index == history.cursor
                    TextButton(onClick = { request?.let(::navigateHistory) }, enabled = historyEnabled && request != null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-history-entry-$index").semantics { selected = active }) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(if (active) copy.get(R.string.bkx_picker_last_confirmed_folder_6352186) else if (index < history.cursor) copy.get(R.string.bkx_picker_previous_folder_adfac48) else copy.get(R.string.bkx_picker_next_folder_f7cc452),
                                style = MaterialTheme.typography.labelMedium)
                            Text(ref.displayName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showHistory = false }) { Text(copy.get(R.string.bkx_picker_close_7d9eb7a)) } },
    )
    val candidate = replacementCandidate
    if (candidate != null && pendingRepair != null) AlertDialog(
        onDismissRequest = { replacementCandidate = null },
        title = { Text(copy.get(R.string.bkx_picker_replace_favorite_82ac640)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(copy.get(R.string.bkx_picker_fmt_old, pendingRepair.displayName))
            Text(copy.get(R.string.bkx_picker_fmt_new, candidate.displayName))
            Text(copy.get(R.string.bkx_picker_only_the_favorite_will_be_replaced_saved_job_def_3b01ad8))
        } },
        confirmButton = { TextButton(onClick = {
            val providerUri = candidate.identity.takeIf { StorageReferenceRecovery.providerKind(candidate) != null }
            onEvent(BkxHomeEvent.PinStorageLocation(state.requestId, providerUri, pendingRepair, candidate))
            replacementCandidate = null
        }, enabled = providerAvailable && storageLibraryReady && !state.catalogRefreshing && !state.volumeVerificationPending &&
            (StorageReferenceRecovery.providerKind(candidate) != null || currentRef == candidate),
            modifier = Modifier.testTag("storage-confirm-replacement")) { Text(copy.get(R.string.bkx_picker_replace_95e1543)) } },
        dismissButton = { TextButton(onClick = { replacementCandidate = null }) { Text(copy.get(R.string.bkx_picker_cancel_19766ed)) } },
    )
    if (showBasket && batchActive) AlertDialog(
        onDismissRequest = { showBasket = false },
        title = { Text(copy.get(R.string.bkx_picker_fmt_basket_title, copy.number(batchEntries.size))) },
        text = {
            Column {
                if (batchEntries.isEmpty()) Text(copy.get(R.string.bkx_picker_no_sources_selected_7aec64d))
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("storage-basket-list")) {
                    items(batchEntries, key = { NativeSelectionBasket.identity(it.path) }) { selected ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(selected.name, style = MaterialTheme.typography.bodyMedium)
                                Text(copy.get(R.string.bkx_picker_fmt_kind_path, copy.fixed(if (selected.kind == FilesystemEntryKind.Directory) "Folder" else "File"), selected.path), style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { updateBasket { NativeSelectionBasket.remove(batchEntries, selected) { it.path } } }, enabled = !state.basketVerificationPending,
                                modifier = Modifier.testTag("storage-basket-remove:${selected.path}")) { Text(copy.get(R.string.bkx_picker_remove_c3812fc)) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showBasket = false }) { Text(copy.get(R.string.bkx_picker_done_11a6767)) } },
        dismissButton = { TextButton(onClick = { updateBasket { emptyList() } }, enabled = batchEntries.isNotEmpty() && !state.basketVerificationPending) { Text(copy.get(R.string.bkx_picker_clear_all_29a390f)) } },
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
        AlertDialog(onDismissRequest = { confirmClearRecent = false }, title = { Text(copy.get(R.string.bkx_picker_clear_recent_locations_28c043c)) },
            text = { Text(copy.get(R.string.bkx_picker_this_removes_the_private_recent_history_only_fav_8addbe8)) },
            confirmButton = { TextButton(onClick = {
                confirmClearRecent = false
                onEvent(BkxHomeEvent.ClearStorageVisits(state.requestId))
            }, modifier = Modifier.testTag("storage-confirm-clear-recent")) { Text(copy.get(R.string.bkx_picker_clear_83b12c2)) } },
            dismissButton = { TextButton(onClick = { confirmClearRecent = false }) { Text(copy.get(R.string.bkx_picker_cancel_19766ed)) } })
    }
    if (showManual) {
        AlertDialog(
            onDismissRequest = { showManual = false },
            title = { Text(copy.get(R.string.bkx_picker_enter_folder_path_2f8d8e6)) },
            text = {
                OutlinedTextField(value = manualPath, onValueChange = { manualPath = it },
                    label = { Text(copy.get(R.string.bkx_picker_folder_path_98bca2f)) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("storage-picker-manual-path"))
            },
            confirmButton = {
                TextButton(onClick = { showManual = false; navigate(manualPath) },
                    enabled = StoragePickerPolicy.acceptsPath(target, manualPath, state.boundary),
                    modifier = Modifier.testTag("storage-picker-open-path")) { Text(copy.get(R.string.bkx_picker_open_folder_6a90840)) }
            },
            dismissButton = { TextButton(onClick = { showManual = false }) { Text(copy.get(R.string.bkx_picker_cancel_19766ed)) } },
        )
    }
}
