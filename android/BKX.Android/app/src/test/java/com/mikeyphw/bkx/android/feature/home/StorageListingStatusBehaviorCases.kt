package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

object StorageListingStatusBehaviorCases {
    private const val local = "/storage/emulated/0/Download"
    private const val usb = "/storage/ABCD-1234"
    private val entry = FilesystemBrowserEntry("$local/a.zip", "a.zip", FilesystemEntryKind.File)
    private fun state(path: String = local) = FilesystemBrowserUiState(open = true,
        target = FilesystemSelectionTarget.BackupSource, requestId = "listing", currentPath = path, listedPath = path,
        entries = if (path == local) listOf(entry) else listOf(FilesystemBrowserEntry("$path/a.zip", "a.zip", FilesystemEntryKind.File)))
    private fun status(s: FilesystemBrowserUiState, options: StorageViewOptions = StorageViewOptions()): StorageListingStatus =
        StorageListingStatusPolicy.resolve(s, StorageDirectoryViewPolicy.resolve(s, options), options)
    private fun expect(s: FilesystemBrowserUiState, phase: StorageListingPhase, options: StorageViewOptions = StorageViewOptions()) {
        check(status(s, options).phase == phase) { "Expected $phase, got ${status(s, options)}" }
        if (!phase.current) {
            check(!StorageListingStatusPolicy.canShowEntries(s))
            check(StorageDirectoryViewPolicy.resolve(s, options).let { it.entries.isEmpty() && !it.more })
        }
    }
    fun loadingAndFailureNeverExposeStaleRows() {
        val s = state()
        expect(s, StorageListingPhase.Ready)
        expect(s.copy(open = false), StorageListingPhase.ChooseLocation)
        expect(s.copy(currentPath = "", listedPath = null, entries = emptyList()), StorageListingPhase.ChooseLocation)
        expect(s.copy(loading = true, entries = emptyList(), listedPath = null), StorageListingPhase.Loading)
        val more = s.copy(loading = true, nextOffset = null, listedPath = null)
        expect(more, StorageListingPhase.LoadingMore)
        check(!more.canUseCurrentFolder && !more.canSelect(entry.path, false))
        val failed = s.copy(error = "Permission denied", listedPath = null)
        expect(failed, StorageListingPhase.ListingFailed)
        check(status(failed).detail == "Permission denied" && status(failed).phase.action == StorageListingAction.RetryListing)
        expect(s.copy(listedPath = "/other"), StorageListingPhase.Unlisted)
        expect(s.copy(target = FilesystemSelectionTarget.RepositoryRemote), StorageListingPhase.ChooseLocation)
        expect(s.copy(catalogRefreshing = true), StorageListingPhase.Ready)
    }
    fun emptyFilteredAndIncompleteAreDistinct() {
        val s = state()
        expect(s.copy(entries = emptyList()), StorageListingPhase.Empty)
        val query = StorageViewOptions(query = "missing")
        expect(s, StorageListingPhase.FilteredEmpty, query)
        check(status(s, query).phase.action == StorageListingAction.ClearFilter)
        val partial = s.copy(nextOffset = 500)
        expect(partial, StorageListingPhase.PartialEmpty, query)
        check(StorageDirectoryViewPolicy.resolve(partial, query).more)
        expect(partial.copy(entries = emptyList()), StorageListingPhase.PartialEmpty)
        check(s.copy(entries = emptyList()).canUseCurrentFolder)
        expect(s.copy(entries = emptyList(), showHidden = false), StorageListingPhase.Empty)
    }
    fun volumeObservationsAndSafeRecovery() {
        val endpoint = StorageEndpoint.RemovableVolume(usb, "abcd")
        val mounted = StorageCatalogEntry("USB", StorageCapabilityDiscovery.local(endpoint, true, null,
            LocalStorageObservation(exists = true, directory = true, mounted = true, readOnlyMount = true)))
        val s = state(usb).copy(storageCatalog = listOf(mounted))
        expect(s, StorageListingPhase.Ready)
        expect(s.copy(target = FilesystemSelectionTarget.BackupDestination), StorageListingPhase.Ready)
        check(!s.copy(target = FilesystemSelectionTarget.BackupDestination).canUseCurrentFolder)
        expect(s.copy(catalogRefreshing = true, error = "old error"), StorageListingPhase.RefreshingVolume)
        check(status(s.copy(catalogRefreshing = true, error = "old error")).detail == null)
        expect(s.copy(volumeVerificationPending = true), StorageListingPhase.VerifyingVolume)
        val removed = s.copy(storageCatalog = RemovableVolumePolicy.reconcileCatalog(s.storageCatalog, emptyList()))
        expect(removed, StorageListingPhase.VolumeUnavailable)
        check(status(removed).phase.action == StorageListingAction.RefreshLocations)
        expect(s.copy(storageCatalog = emptyList()), StorageListingPhase.VolumeUnavailable)
        expect(s.copy(storageCatalog = listOf(mounted, mounted)), StorageListingPhase.VolumeUnavailable)
        val changed = s.copy(error = "Storage identity changed", listedPath = null)
        expect(changed, StorageListingPhase.VolumeListingFailed)
        check(status(changed).phase.action == StorageListingAction.ChooseLocation)
        expect(s.copy(listedPath = null), StorageListingPhase.VolumeUnlisted)
        expect(state("/mnt/media_rw/ABCD-1234"), StorageListingPhase.VolumeUnavailable)
    }
    @JvmStatic fun main(args: Array<String>) {
        loadingAndFailureNeverExposeStaleRows(); emptyFilteredAndIncompleteAreDistinct(); volumeObservationsAndSafeRecovery()
        println("STGUI10 listing states: 3 groups PASS")
    }
}
