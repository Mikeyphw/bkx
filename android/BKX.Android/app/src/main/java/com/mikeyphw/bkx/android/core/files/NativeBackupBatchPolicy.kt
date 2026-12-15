package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupSourceKind
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES

/** A bounded picker-session basket. Each cross-directory item must be independently verified.
 * Removable, privileged and provider paths retain their individually verified selection routes. */
data class NativeBackupBatch(val requestId: String, val directory: String, val showHidden: Boolean,
    val entries: List<FilesystemBrowserEntry>)

object NativeBackupBatchPolicy {
    fun available(state: FilesystemBrowserUiState): Boolean = state.requestId.isNotBlank() &&
        state.target == FilesystemSelectionTarget.BackupSource && !state.folderOnly && state.listingCurrent && !state.projectionIncomplete &&
        !state.volumeVerificationPending && !state.basketVerificationPending && native(state.currentPath, state)

    private fun native(path: String, state: FilesystemBrowserUiState): Boolean =
        AndroidPathPolicy.storageEndpoint(path) is StorageEndpoint.NativePath &&
            !RemovableVolumePolicy.isObservedVolumePath(path) &&
            RemovableVolumePolicy.observedSelection(path, state.storageCatalog) == null

    private fun validPath(state: FilesystemBrowserUiState, path: String): Boolean =
        path.startsWith('/') && path == AndroidPathPolicy.canonicalize(path) &&
            path.none { it.isISOControl() || it == '\\' } && native(path, state) &&
            StoragePickerPolicy.selectionIssue(FilesystemSelectionTarget.BackupSource, path, state.boundary, state.storageCatalog) == null

    private fun alreadyAdded(draft: BackupPlanDraft, path: String): Boolean =
        draft.sources.any { source -> source.filesystemPath?.let {
            NativeSelectionBasket.overlaps(AndroidPathPolicy.canonicalize(it), path)
        } == true || source.identity.startsWith("path:") && StoragePathIdentity.same(source.identity.removePrefix("path:"), path) }

    fun remaining(draft: BackupPlanDraft): Int = (MAX_BACKUP_SOURCES -
        draft.sources.count { it.kind == BackupSourceKind.Filesystem }).coerceIn(0, MAX_BACKUP_SOURCES)

    fun eligible(state: FilesystemBrowserUiState, draft: BackupPlanDraft, entry: FilesystemBrowserEntry): Boolean =
        available(state) && entry.selectable && validPath(state, entry.path) &&
            StoragePathIdentity.listedNativeChild(entry.path, state) &&
            state.uniqueEntry(entry.path) == entry &&
            (entry.kind == FilesystemEntryKind.Directory || state.canSelect(entry.path, false)) &&
            !alreadyAdded(draft, entry.path)

    fun recoveryPathAllowed(state: FilesystemBrowserUiState, path: String): Boolean =
        validPath(state, path) && !SavedStoragePolicy.isPrivateTransientPath(path)

    /** A recovered session is only a proposal. The currently observed catalog and draft must
     * still admit every path. Final submission always uses prepareBasket and fresh stat calls. */
    fun recoveryEntries(state: FilesystemBrowserUiState, draft: BackupPlanDraft,
        session: PickerInterruptedSession, now: Long): List<FilesystemBrowserEntry> {
        require(state.open && state.requestId.isNotBlank() && state.target == FilesystemSelectionTarget.BackupSource && !state.folderOnly &&
            !state.catalogRefreshing && !state.volumeVerificationPending && !state.basketVerificationPending)
        require(PickerRecoveryCodec.decode(PickerRecoveryCodec.encode(session), now) == session)
        require(session.draftKey == PickerRecoveryCodec.draftKey(draft.fingerprint()))
        require(recoveryPathAllowed(state, session.directory) && draft.sources.all { it.kind == BackupSourceKind.Filesystem })
        require(session.entries.size <= remaining(draft) && session.entries.all { recoveryPathAllowed(state, it.path) && !alreadyAdded(draft, it.path) })
        return session.entries.map { item -> FilesystemBrowserEntry(item.path, item.path.substringAfterLast('/'),
            if (item.directory) FilesystemEntryKind.Directory else FilesystemEntryKind.File, item.size, item.modified) }
    }

    /** Validate the basket envelope and every independent path before dispatching stat requests.
     * The currently viewed directory is a request binding, not the parent of every source. */
    fun prepareBasket(state: FilesystemBrowserUiState, draft: BackupPlanDraft, batch: NativeBackupBatch): List<FilesystemBrowserEntry> {
        require(state.open && state.requestId.isNotBlank() && batch.requestId == state.requestId &&
            batch.directory == state.currentPath && batch.showHidden == state.showHidden &&
            state.target == FilesystemSelectionTarget.BackupSource && !state.folderOnly && state.listingCurrent && !state.projectionIncomplete &&
            !state.volumeVerificationPending && !state.basketVerificationPending) { "Selection is no longer current. Reopen the folder and review the basket." }
        require(draft.sources.all { it.kind == BackupSourceKind.Filesystem }) { "Remove the incompatible source before adding files." }
        require(batch.entries.isNotEmpty() && batch.entries.size <= remaining(draft)) { "Choose no more than ${remaining(draft)} additional sources." }
        NativeSelectionBasket.requireDisjoint(batch.entries) { it.path }
        require(batch.entries.all { it.selectable && validPath(state, it.path) && !alreadyAdded(draft, it.path) }) {
            "A selected source is unavailable, unsupported or overlaps an existing source. Review the basket."
        }
        return batch.entries.toList()
    }

    /** All observations must belong to this exact, ordered set. No partial draft update. */
    fun applyVerifiedBasket(state: FilesystemBrowserUiState, draft: BackupPlanDraft, batch: NativeBackupBatch,
        observations: List<FilesystemBrowserEntry>): BackupPlanDraft {
        val expected = prepareBasket(state, draft, batch)
        require(observations.size == expected.size && expected.zip(observations).all { (selected, actual) ->
            actual.selectable && NativeSelectionBasket.matchesEntryObservation(selected.path, selected.sizeBytes, selected.modifiedAtEpochMillis,
                selected.kind == FilesystemEntryKind.Directory, actual.path, actual.kind == FilesystemEntryKind.Directory, actual.sizeBytes, actual.modifiedAtEpochMillis)
        }) { "A selected source changed or could not be verified. Remove it and select it again." }
        return draft.addSources(expected.map { BackupSourceSelection("path:${it.path}", it.path.substringAfterLast('/').ifBlank { it.path }, it.path) })
    }

    /** Pure all-or-nothing admission. The ViewModel dispatches the normal draft update only on success. */
    fun apply(state: FilesystemBrowserUiState, draft: BackupPlanDraft, batch: NativeBackupBatch): BackupPlanDraft {
        require(batch.requestId == state.requestId && batch.directory == state.currentPath && batch.showHidden == state.showHidden && available(state)) {
            "Selection is no longer current. Select the files again."
        }
        require(batch.entries.isNotEmpty() && batch.entries.size <= remaining(draft)) { "Choose no more than ${remaining(draft)} additional sources." }
        require(batch.entries.all { eligible(state, draft, it) }) { "A selected file is no longer available or was already added." }
        NativeSelectionBasket.requireDisjoint(batch.entries) { it.path }
        val items = batch.entries.map { BackupSourceSelection("path:${it.path}", it.path.substringAfterLast('/').ifBlank { it.path }, it.path) }
        return draft.addSources(items)
    }
}
