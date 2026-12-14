package com.mikeyphw.bkx.android.core.files

object StorageLibraryBehaviorCases {
    private val source = FilesystemSelectionTarget.SavedArchiveSource
    private val dest = FilesystemSelectionTarget.SavedArchiveDestination
    private val uri = "content://provider.example/tree/private-document-123"
    private fun catalog(endpoint: StorageEndpoint, read: CapabilityState = CapabilityState.Unknown, write: CapabilityState = CapabilityState.Unknown): StorageCatalogEntry = StorageCatalogEntry(
        "private label", StorageCapabilityReport(endpoint, mapOf(
            StorageCapability.Read to CapabilityAssessment(read, "private reason"),
            StorageCapability.List to CapabilityAssessment(read, "private reason"),
            StorageCapability.Write to CapabilityAssessment(write, "private reason"),
        )))
    private fun volume(path: String, uuid: String? = "abcd-1234", read: CapabilityState = CapabilityState.Unknown, write: CapabilityState = CapabilityState.Unknown) =
        catalog(StorageEndpoint.RemovableVolume(path, uuid), read, write)
    private fun folder(path: String) = checkNotNull(StorageLibraryPolicy.folder(path, emptyList()))
    fun boundsAndReplacement() {
        val first = folder("/storage/emulated/0/photos")
        val second = folder("/storage/emulated/0/docs")
        val empty = StorageLibrary()
        check(empty.pin(first).pin(first).favorites == listOf(first))
        check(empty.pin(first).pin(second, first).favorites == listOf(second))
        check(empty.pin(first).pin(second).pin(second, first).favorites == listOf(second))
        check(runCatching { empty.pin(second, first) }.isFailure)
        var value = empty
        repeat(StorageLibrary.MAX_FAVORITES) { value = value.pin(folder("/safe/f$it")) }
        check(runCatching { value.pin(first) }.isFailure)
        repeat(StorageLibrary.MAX_RECENT + 10) { value = value.visit(folder("/safe/r$it"), it.toLong()) }
        check(value.recent.size == StorageLibrary.MAX_RECENT)
        val last = value.recent.last().ref
        value = value.visit(last, 100)
        check(value.recent.first().ref == last && value.recent.count { it.ref == last } == 1)
        check(value.forget(last).recent.none { it.ref == last })
        check(value.clearRecent().recent.isEmpty() && value.clearRecent().favorites == value.favorites)
        check(runCatching { StorageLibrary(listOf(first, first)) }.isFailure)
    }
    fun durableVolumeRelocation() {
        val first = volume("/storage/ABCD")
        val ref = checkNotNull(StorageLibraryPolicy.folder("/storage/ABCD/photos", listOf(first)))
        check(ref.identity == "bkx-volume://abcd-1234/photos" && ref.kind == StorageLocationKind.Volume)
        check(StorageLibraryPolicy.resolve(ref, source, listOf(volume("/storage/RELOCATED")), null, false).path == "/storage/RELOCATED/photos")
        check(StorageLibraryPolicy.resolve(ref, source, listOf(volume("/storage/ABCD", "replacement")), null, false).status == LocationStatus.VolumeUnavailable)
        check(StorageLibraryPolicy.resolve(ref, source, listOf(first, volume("/storage/OTHER")), null, false).status == LocationStatus.VolumeUnavailable)
        val contradictory = listOf(first, volume("/storage/ABCD", "replacement"))
        check(StorageLibraryPolicy.resolve(ref, source, contradictory, null, false).status == LocationStatus.VolumeUnavailable)
        check(StorageLibraryPolicy.folder("/storage/ABCD/photos", contradictory) == null)
        check(StorageLibraryPolicy.resolve(ref, source, emptyList(), null, false).status == LocationStatus.VolumeUnavailable)
        check(StorageLibraryPolicy.resolve(ref, dest, listOf(volume("/storage/ABCD", write = CapabilityState.Unavailable)), null, false).status == LocationStatus.ReadOnly)
        check(StorageLibraryPolicy.resolve(ref, source, listOf(first), null, true).status == LocationStatus.RefreshRequired)
        check(StorageLibraryPolicy.folder("/storage/ABCD/photos", listOf(volume("/storage/ABCD", null))) == null)
        check(StorageLibraryPolicy.folder("/mnt/media_rw/ABCD/photos", listOf(catalog(StorageEndpoint.RemovableVolume("/mnt/media_rw/ABCD", null, privileged = true, mountIdentity = "a".repeat(64))))) == null)
    }
    fun providerPermissionAndTarget() {
        check(StorageLibraryPolicy.provider(uri, PickerProviderKind.Tree, false) == null)
        val ref = checkNotNull(StorageLibraryPolicy.provider(uri, PickerProviderKind.Tree, true))
        check(StorageLibraryPolicy.resolve(ref, source, emptyList(), null, false).status == LocationStatus.GrantMissing)
        val row = catalog(StorageEndpoint.SafTree(uri))
        check(StorageLibraryPolicy.resolve(ref, source, listOf(row), null, false).provider == PickerProviderKind.Tree)
        check(StorageLibraryPolicy.resolve(ref, source, listOf(catalog(StorageEndpoint.SafTree(uri), read = CapabilityState.Unavailable)), null, false).status == LocationStatus.GrantMissing)
        check(StorageLibraryPolicy.resolve(ref, dest, listOf(catalog(StorageEndpoint.SafTree(uri), write = CapabilityState.Unavailable)), null, false).status == LocationStatus.ReadOnly)
        check(StorageLibraryPolicy.resolve(ref, FilesystemSelectionTarget.RestoreDestination, listOf(row), null, false).status == LocationStatus.Restricted)
        check(StorageLibraryPolicy.provider(uri, PickerProviderKind.Document, true) == null)
        check(StorageLibraryPolicy.provider("$uri?token=secret", PickerProviderKind.Tree, true) == null)
    }
    fun routesAndStaging() {
        val root = folder("/data/data/com.termux/files/home")
        check(root.kind == StorageLocationKind.Privileged)
        check(StorageLibraryPolicy.resolve(root, source, emptyList(), null, false).status == LocationStatus.RootUnavailable)
        check(StorageLibraryPolicy.resolve(root, source, listOf(catalog(StorageEndpoint.PrivilegedPath("/data/data/com.termux/files"))), null, false).path == root.identity)
        listOf("/a/../b", "/storage/ABCD/folder", "/mnt/media_rw/ABCD", "/data/user/0/app/cache/bkx/provider-staging", "/data/user/0/app/files/bkx-provider-output", "/data/user/0/app/files/bkx/requests/a").forEach { check(StorageLibraryPolicy.folder(it, emptyList()) == null) { it } }
        val local = folder("/storage/emulated/0/photos")
        val shared = StorageEndpoint.NativePath("/storage/emulated/0")
        check(StorageLibraryPolicy.resolve(local, source, listOf(catalog(shared, read = CapabilityState.Unavailable)), null, false).status == LocationStatus.LocalUnavailable)
        check(StorageLibraryPolicy.resolve(local, dest, listOf(catalog(shared, write = CapabilityState.Unavailable)), null, false).status == LocationStatus.ReadOnly)
        val remote = folder("rclone://test/photos")
        check(StorageLibraryPolicy.resolve(remote, dest, emptyList(), null, false).status == LocationStatus.RemoteUnavailable)
        val remoteRoot = catalog(StorageEndpoint.Rclone("rclone://test"))
        check(StorageLibraryPolicy.resolve(remote, dest, listOf(remoteRoot), null, false).path == remote.identity)
        check(StorageLibraryPolicy.resolve(remote, source, listOf(remoteRoot), null, false).status == LocationStatus.Restricted)
        check(StorageLibraryPolicy.folder("rclone://test/%2e%2e/secret", emptyList()) == null)
    }
    fun redactedExport() {
        val ref = checkNotNull(StorageLibraryPolicy.provider(uri, PickerProviderKind.Tree, true))
        val lib = StorageLibrary().pin(ref).visit(folder("/data/data/com.termux/files/home/private-path"), 1)
        val text = StorageLibraryPolicy.diagnosticExport(lib, source, listOf(catalog(StorageEndpoint.SafTree(uri))), null, false, listOf("Failure", "Success", "token=secret"))
        listOf("private-document-123", "provider.example", "private-path", "private label", "private reason", "token=secret", "content://").forEach { check(it !in text) }
        check("Operation Failure: 1" in text && "Operation Success: 1" in text && "Favorites: 1; recent locations: 1" in text)
        check("private-document-123" !in ref.toString())
    }
    fun uncertainPersistenceFence() {
        val healthy = StorageLibraryWriteFence()
        healthy.commit { true }
        healthy.checkReadable()
        for (write in listOf<() -> Boolean>({ false }, { error("simulated commit exception") })) {
            val fence = StorageLibraryWriteFence()
            check(runCatching { fence.commit(write) }.isFailure)
            check(runCatching { fence.checkReadable() }.isFailure)
            var retried = false
            check(runCatching { fence.commit { retried = true; true } }.isFailure)
            check(!retried)
        }
    }
    @JvmStatic fun main(args: Array<String>) {
        val tests = listOf(::boundsAndReplacement, ::durableVolumeRelocation, ::providerPermissionAndTarget, ::routesAndStaging, ::redactedExport, ::uncertainPersistenceFence)
        tests.forEach { it(); println("PASS ${it.name}") }
    }
}
