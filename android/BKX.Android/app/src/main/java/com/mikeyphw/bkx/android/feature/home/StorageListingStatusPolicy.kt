package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy

internal enum class StorageListingAction { None, ChooseLocation, RetryListing, RefreshLocations, ClearFilter }

internal enum class StorageListingPhase(
    val title: String,
    val guidance: String,
    val action: StorageListingAction = StorageListingAction.None,
    val busy: Boolean = false,
    val caution: Boolean = false,
    val current: Boolean = false,
) {
    ChooseLocation("Choose a storage location", "Open a location before browsing files.", StorageListingAction.ChooseLocation),
    RefreshingVolume("Refreshing storage locations", "Waiting for current volume observations.", busy = true),
    VerifyingVolume("Checking storage identity", "Wait until this volume is verified before selecting files or folders.", busy = true),
    VolumeUnavailable("Storage volume unavailable", "The volume may be disconnected or inaccessible. Refresh locations, then choose a currently available volume.", StorageListingAction.RefreshLocations, caution = true),
    Loading("Opening folder", "Reading directory entries…", busy = true),
    LoadingMore("Loading more entries", "Selection is paused until the updated listing is ready.", busy = true),
    ListingFailed("Could not open location", "Try again or choose another storage location.", StorageListingAction.RetryListing, caution = true),
    VolumeListingFailed("Reopen storage location", "Choose the volume again to check its current identity and access.", StorageListingAction.ChooseLocation, caution = true),
    Unlisted("Folder not loaded", "Open the folder to obtain a current listing.", StorageListingAction.RetryListing),
    VolumeUnlisted("Storage location not verified", "Choose a current storage location before browsing.", StorageListingAction.ChooseLocation),
    Empty("No entries to show", "This listing contains no entries available to the picker.", current = true),
    FilteredEmpty("No matching entries", "Change the search or filter to see other entries in this folder.", StorageListingAction.ClearFilter, current = true),
    PartialEmpty("No matching loaded entries", "Results are incomplete. Load more entries or resume loading the whole folder.", current = true),
    Ready("", "", current = true),
}

internal data class StorageListingStatus(val phase: StorageListingPhase, val detail: String? = null) {
    val showEntries: Boolean get() = phase.current
}

/** Projects existing request/listing observations, never inferring a permission grant, a
 * disconnected device from an exception string, or a new mount from a historical path. */
internal object StorageListingStatusPolicy {
    private fun allowedPath(state: FilesystemBrowserUiState): Boolean =
        state.target?.let { StoragePickerPolicy.acceptsPath(it, state.currentPath, state.boundary) } == true

    private fun readableVolume(state: FilesystemBrowserUiState): Boolean {
        if (!RemovableVolumePolicy.isObservedVolumePath(state.currentPath)) return true
        val mount = RemovableVolumePolicy.observedSelection(state.currentPath, state.storageCatalog)
        return RemovableVolumePolicy.usable(mount, destination = false) &&
            (!RemovableVolumePolicy.isPrivilegedVolumePath(state.currentPath) ||
                (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity != null)
    }

    fun canShowEntries(state: FilesystemBrowserUiState): Boolean = state.listingCurrent && !state.projectionIncomplete &&
        state.currentPath.isNotBlank() && allowedPath(state) && !state.volumeVerificationPending &&
        !(state.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(state.currentPath)) && readableVolume(state)

    fun resolve(state: FilesystemBrowserUiState, view: StorageDirectoryView, options: StorageViewOptions): StorageListingStatus {
        val volume = RemovableVolumePolicy.isObservedVolumePath(state.currentPath)
        val phase = when {
            !state.open || state.target == null -> StorageListingPhase.ChooseLocation
            state.volumeVerificationPending -> StorageListingPhase.VerifyingVolume
            volume && state.catalogRefreshing -> StorageListingPhase.RefreshingVolume
            volume && !readableVolume(state) -> StorageListingPhase.VolumeUnavailable
            state.loading -> if (state.entries.isEmpty()) StorageListingPhase.Loading else StorageListingPhase.LoadingMore
            state.currentPath.isBlank() || !allowedPath(state) -> StorageListingPhase.ChooseLocation
            state.error != null -> if (volume) StorageListingPhase.VolumeListingFailed else StorageListingPhase.ListingFailed
            !canShowEntries(state) -> if (volume) StorageListingPhase.VolumeUnlisted else StorageListingPhase.Unlisted
            view.entries.isNotEmpty() -> StorageListingPhase.Ready
            view.legacyWindowed || (view.indexed && (view.more || view.windowStart > 0)) -> StorageListingPhase.Ready
            view.more -> StorageListingPhase.PartialEmpty
            options.filtered -> StorageListingPhase.FilteredEmpty
            else -> StorageListingPhase.Empty
        }
        // Busy phases must not show an old failure alongside the current operation.
        val detail = state.error?.takeIf { !phase.busy && !phase.current && state.open }
        return StorageListingStatus(phase, detail)
    }
}
