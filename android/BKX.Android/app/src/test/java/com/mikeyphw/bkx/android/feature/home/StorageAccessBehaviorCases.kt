package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

object StorageAccessBehaviorCases {
    private val doc = StorageEndpoint.SafDocument("content://provider/document/opaque")
    private val tree = StorageEndpoint.SafTree("content://provider/tree/opaque")
    private val source = FilesystemSelectionTarget.BackupSource
    private val dest = FilesystemSelectionTarget.BackupArchiveDestination
    private fun row(endpoint: StorageEndpoint, read: Boolean, write: Boolean) = StorageCatalogEntry(
        "Provider", StorageCapabilityDiscovery.saf(endpoint, read, writeGrant = write), PersistedGrantObservation(read, write))
    private fun state(target: FilesystemSelectionTarget, rows: List<StorageCatalogEntry>, path: String = "/storage/emulated/0") =
        FilesystemBrowserUiState(open = true, target = target, currentPath = path, listedPath = path, storageCatalog = rows, storageLibraryCatalog = rows)
    private fun access(s: FilesystemBrowserUiState) = StorageAccessPolicy.catalog(s, s.choices.single())!!

    fun advertisedVersusActualGrants() {
        check(StorageAccessPolicy.picker(source, ExternalPickerAction.OpenDocument).status == StorageAccessStatus.RetentionPossible)
        check(StorageAccessPolicy.picker(dest, ExternalPickerAction.OpenTree).status == StorageAccessStatus.RetentionRequired)
        check(StorageAccessPolicy.picker(FilesystemSelectionTarget.SavedArchiveSource, ExternalPickerAction.OpenDocument).status == StorageAccessStatus.RetentionRequired)
        check(StorageAccessPolicy.picker(source, ExternalPickerAction.GetContent).status == StorageAccessStatus.Temporary)
        val s = state(source, listOf(row(doc, true, false)))
        check(access(s).status == StorageAccessStatus.RetainedRead)
        check(access(s).detail.contains("not successful provider access"))
        check(access(s.copy(catalogRefreshing = true)).status == StorageAccessStatus.Checking)
        check(access(s.copy(storageCatalog = s.storageCatalog + s.storageCatalog)).status == StorageAccessStatus.NotVerified)
        check(access(s.copy(storageCatalog = listOf(s.storageCatalog.single().copy(persistedGrant = null)))).status == StorageAccessStatus.NotVerified)
        check(access(state(source, listOf(row(doc, false, true)))).status == StorageAccessStatus.GrantMissing)
        check(access(state(dest, listOf(row(tree, true, true)))).status == StorageAccessStatus.RetainedReadWrite)
        check(access(state(dest, listOf(row(tree, true, false)))).status == StorageAccessStatus.GrantMissing)
        check(runCatching { StorageCatalogEntry("Not a provider", StorageCapabilityReport(StorageEndpoint.NativePath("/a")), PersistedGrantObservation(true, false)) }.isFailure)
        check(StoragePickerLocationPolicy.items(s, true).single().details.any { it.contains("Retained read permission observed") })
        check(StoragePickerLocationPolicy.items(s.copy(catalogRefreshing = true), true).single().details.none { it.contains("Retained read permission observed") })
    }

    fun routeTruth() {
        for (target in FilesystemSelectionTarget.entries) for (action in ExternalPickerPolicy.actions(target)) {
            val result = StorageAccessPolicy.picker(target, action)
            check(result.status != StorageAccessStatus.RetainedRead && result.status != StorageAccessStatus.RetainedReadWrite)
            if (target.destination) check(result.route.contains("staged publication") && result.detail.contains("read/write"))
            else if (target.editor) check(result.route.contains("saved reference"))
            else if (action.kind == PickerProviderKind.Tree) check(result.route.contains("staged read") && !result.detail.contains("stream directly"))
            else check(result.route.contains("streaming or staging") && result.detail.contains("may stream"))
            if (action.transientOnly) check(result.detail.contains("cannot retain a new grant"))
        }
        val s = state(source, emptyList())
        check(StorageAccessPolicy.current(s)!!.status == StorageAccessStatus.ObservedListing)
        check(StorageAccessPolicy.current(s.copy(loading = true))!!.status == StorageAccessStatus.Checking)
        check(StorageAccessPolicy.current(s.copy(listedPath = "/other"))!!.status == StorageAccessStatus.NotVerified)
        check(StorageAccessPolicy.current(s.copy(error = "failed"))!!.status == StorageAccessStatus.Unavailable)
        val root = state(source, emptyList(), "/data/data")
        check(StorageAccessPolicy.current(root)!!.status == StorageAccessStatus.RootRequired)
        val remote = state(FilesystemSelectionTarget.TransferSource, emptyList(), "rclone://remote/test")
        check(StorageAccessPolicy.current(remote)!!.route.contains("Rclone"))
        check(StorageAccessPolicy.current(s.copy(currentPath = "rclone://remote/test")) == null)
        val usb = StorageEndpoint.RemovableVolume("/storage/ABCD-1234", "abcd")
        val mounted = StorageCatalogEntry("USB", StorageCapabilityReport(usb, mapOf(
            StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "listed"),
            StorageCapability.Write to CapabilityAssessment(CapabilityState.Unavailable, "read only"))))
        val volume = state(source, listOf(mounted), "/storage/ABCD-1234/folder")
        check(StorageAccessPolicy.current(volume)!!.status == StorageAccessStatus.ReadOnly)
        check(StorageAccessPolicy.current(volume.copy(volumeVerificationPending = true))!!.status == StorageAccessStatus.Checking)
        check(StorageAccessPolicy.current(volume.copy(storageCatalog = emptyList()))!!.status == StorageAccessStatus.Unavailable)
    }

    fun savedGrantAndAccessBoundaries() {
        val ref = StorageLocationRef(StorageLocationKind.ProviderTree, tree.uri)
        val s = state(dest, listOf(row(tree, true, true)))
        fun resolved(state: FilesystemBrowserUiState) = StorageLibraryPolicy.resolve(ref, dest, state.storageLibraryCatalog, state.boundary, state.catalogRefreshing)
        check(StorageAccessPolicy.saved(s, ref, resolved(s))!!.status == StorageAccessStatus.RetainedReadWrite)
        val missing = s.copy(storageLibraryCatalog = emptyList())
        check(StorageAccessPolicy.saved(missing, ref, resolved(missing))!!.status == StorageAccessStatus.GrantMissing)
        val stale = s.copy(catalogRefreshing = true)
        check(StorageAccessPolicy.saved(stale, ref, resolved(stale))!!.status == StorageAccessStatus.Checking)
        val readOnly = s.copy(storageLibraryCatalog = listOf(row(tree, true, false)))
        check(StorageAccessPolicy.saved(readOnly, ref, resolved(readOnly))!!.status == StorageAccessStatus.GrantMissing)
        val duplicate = s.copy(storageLibraryCatalog = s.storageLibraryCatalog + s.storageLibraryCatalog)
        check(StorageAccessPolicy.saved(duplicate, ref, resolved(duplicate))!!.status != StorageAccessStatus.RetainedReadWrite)
        val blocked = state(dest, listOf(row(tree, true, false)))
        check(!StoragePickerLocationPolicy.items(blocked, true).single().enabled)
        check(!StoragePickerLocationPolicy.items(s, false).single().enabled)
    }
    @JvmStatic fun main(args: Array<String>) {
        advertisedVersusActualGrants(); routeTruth(); savedGrantAndAccessBoundaries()
        println("STGUI06 access presentation: 3 groups PASS")
    }
}
