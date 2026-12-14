package com.mikeyphw.bkx.android.core.files

object SavedStorageBehaviorCases {
    private fun entry(path: String, uuid: String?, readOnly: Boolean = false): StorageCatalogEntry {
        val volume = StorageEndpoint.RemovableVolume(path, uuid)
        return StorageCatalogEntry("USB", StorageCapabilityDiscovery.local(volume, true, null,
            LocalStorageObservation(exists = true, directory = true, mounted = true, readOnlyMount = readOnly)))
    }
    fun identities() {
        val old = entry("/storage/usb", "1234-abcd")
        val stable = SavedStoragePolicy.persistPath("/storage/usb/photos/a b", listOf(old), false)
        check(stable == "bkx-volume://1234-abcd/photos/a b")
        val ref = requireNotNull(SavedStoragePolicy.reference(stable, false))
        check(SavedStoragePolicy.resolveVolume(ref, listOf(entry("/storage/new", "1234-abcd"))).path == "/storage/new/photos/a b")
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, listOf(entry("/storage/usb", "different"))) }.isFailure)
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, listOf(old, entry("/storage/other", "1234-abcd"))) }.isFailure)
        check(runCatching { SavedStoragePolicy.resolveVolume(ref.copy(destination = true), listOf(entry("/storage/usb", "1234-abcd", true))) }.isFailure)
        check(runCatching { SavedStoragePolicy.persistPath("/storage/usb/a", listOf(entry("/storage/usb", null)), false) }.isFailure)
        listOf("bkx-volume://abc/../x", "bkx-volume://ABC/x", "bkx-volume://abc/a//b", "bkx-volume://abc/%2e%2e", "CONTENT://docs/document/a").forEach {
            check(runCatching { SavedStoragePolicy.reference(it, false) }.isFailure) { it }
        }
    }
    fun integrationBoundaries() {
        val old = entry("/storage/OLD", "1234-abcd")
        val live = entry("/storage/NEW", "1234-abcd")
        val fresh = listOf(live)
        val history = RemovableVolumePolicy.reconcileCatalog(listOf(old), fresh)
        check(history.size == 2)
        check(SavedStoragePolicy.persistPath("/storage/NEW/photos", fresh, false) == "bkx-volume://1234-abcd/photos")
        check(runCatching { SavedStoragePolicy.persistPath("/storage/OLD/photos", history, false) }.isFailure)
        check(runCatching { SavedStoragePolicy.persistPath("/storage/NEW/photos", history, false) }.isFailure)
        // Even with a unique UUID, a contradictory root observation is not an identity.
        val ref = requireNotNull(SavedStoragePolicy.reference("bkx-volume://1234-abcd/photos", false))
        val contradictory = listOf(live, entry("/storage/NEW", "replacement"))
        check(RemovableVolumePolicy.containingMount("/storage/NEW/photos", contradictory) == null)
        check(runCatching { SavedStoragePolicy.persistPath("/storage/NEW/photos", contradictory, false) }.isFailure)
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, contradictory) }.isFailure)
        check(runCatching { SavedStoragePolicy.resolveVolume(ref.copy(relative = "../escape"), fresh) }.isFailure)
        check(runCatching { SavedStoragePolicy.resolveVolume(ref.copy(uuid = "other"), fresh) }.isFailure)
        val secondary = StorageCatalogEntry("native", StorageCapabilityReport(StorageEndpoint.NativePath("/storage/NEW")))
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, listOf(live, secondary)) }.isFailure)
        val denied = StorageCatalogEntry("denied", StorageCapabilityReport(live.endpoint, mapOf(
            StorageCapability.Read to CapabilityAssessment(CapabilityState.Unavailable, "denied"))))
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, listOf(denied)) }.isFailure)
        check(runCatching { SavedStoragePolicy.persistPath("/storage/NEW/photos", listOf(denied), false) }.isFailure)
        listOf("/data/user/0/app/cache/bkx/provider-staging", "/data/user/0/app/files/bkx-provider-output", "/data/user/0/app/files/bkx/requests", "/data/user/0/app/files/bkx/requests/x", "/data/user/0/app/cache/bkx/a/../provider-staging").forEach {
            check(runCatching { SavedStoragePolicy.requirePersistablePath(it) }.isFailure)
            check(runCatching { SavedStoragePolicy.persistPath(it, emptyList(), false) }.isFailure)
        }
        listOf("/storage/emulated/0/Documents/requests", "/storage/emulated/0/Documents/provider-staging", "/storage/emulated/0/Documents/bkx-provider-output-old").forEach {
            SavedStoragePolicy.requirePersistablePath(it)
            check(StorageLibraryPolicy.folder(it, emptyList()) != null)
        }
        listOf("content://docs/document/a?", "content://docs/document/a#", "bkx-volume://abc/" + "é".repeat(3000)).forEach {
            check(runCatching { SavedStoragePolicy.reference(it, false) }.isFailure)
        }
    }
    fun providerRoutes() {
        val uri = "content://documents/document/a"
        val tree = "content://documents/tree/a"
        check(SavedStoragePolicy.references("backup.create", listOf(uri), tree, null).size == 2)
        check(SavedStoragePolicy.references("transfer.run", listOf(uri), "/tmp/out", "push").size == 1)
        check(runCatching { SavedStoragePolicy.references("backup.snapshot", listOf(uri), null, null) }.isFailure)
        check(runCatching { SavedStoragePolicy.references("transfer.run", listOf(uri), "/tmp/out", "sync") }.isFailure)
        check(runCatching { SavedStoragePolicy.references("backup.create", listOf(uri), uri, null) }.isFailure)
        listOf("/storage/usb/path", "/mnt/media_rw/usb/a", "/data/user/0/bkx/cache/bkx/provider-staging/item-a/file", "/data/user/0/bkx/files/bkx-provider-output/export-a").forEach {
            check(runCatching { SavedStoragePolicy.requirePersistablePath(it) }.isFailure)
        }
        check(StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.SavedArchiveSource, PickerProviderKind.Document, uri))
        check(StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.SavedArchiveDestination, PickerProviderKind.Tree, tree))
        check(!StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.SavedJobSource, PickerProviderKind.Document, uri))
    }
    @JvmStatic fun main(args: Array<String>) {
        identities(); providerRoutes(); integrationBoundaries()
        println("STG12/STG15 saved storage identity behavior: PASS (3 groups)")
    }
}
