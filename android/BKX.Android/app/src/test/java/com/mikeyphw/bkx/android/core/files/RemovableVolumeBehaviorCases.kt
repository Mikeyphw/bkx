package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.root.RootFallbackBehaviorCases

object RemovableVolumeBehaviorCases {
    private const val ROOT = "/storage/1234-ABCD"
    private val primary = RemovableMountObservation(ROOT, "1234-ABCD", "Card", VolumeMountState.ReadWrite, VolumeObservationSource.StorageVolume)
    private val fallback = primary.copy(source = VolumeObservationSource.AppExternalDirectory)

    fun publicMountsAndLegacyPaths() {
        check(RemovableVolumePolicy.publicRoot(ROOT) == ROOT)
        check(RemovableVolumePolicy.externalDirectoryRoot("$ROOT/Android/data/com.bkx/files", "com.bkx") == ROOT)
        listOf("/mnt/media_rw/1234-ABCD", "/dev/block/sda", "/storage/emulated", "/storage/self", "/storage/../data", "/storage/usb/child", "/storage/usb\\bad", "/storage/usb\u0000").forEach {
            check(RemovableVolumePolicy.publicRoot(it) == null)
        }
        listOf("$ROOT/Android/data/other/files", "$ROOT/Android/data/com.bkx/cache", "$ROOT/Android/data/com.bkx/files/x", "/mnt/media_rw/usb/Android/data/com.bkx/files").forEach {
            check(RemovableVolumePolicy.externalDirectoryRoot(it, "com.bkx") == null)
        }
        check(RemovableVolumePolicy.isPublicVolumePath("/storage//1234-ABCD/./folder"))
        check(!RemovableVolumePolicy.isPublicVolumePath("/storage/emulated/0/folder"))
        check(!RemovableVolumePolicy.isPublicVolumePath("rclone://remote/folder"))
    }

    fun identitiesAndOrdering() {
        val other = primary.copy(path = "/storage/5678", uuid = "5678", label = "USB disk")
        val observed = RemovableVolumePolicy.discover(listOf(primary, fallback, other))
        check(observed == RemovableVolumePolicy.discover(listOf(other, fallback, primary)))
        check(observed.size == 2 && observed.map { it.id }.distinct().size == 2)
        check(observed.first().id == "removable:uuid:1234-abcd")
        check(RemovableVolumePolicy.discover(listOf(primary.copy(path = "/storage/remounted"))).single().id == observed.first().id)
        val duplicated = RemovableVolumePolicy.discover(listOf(primary, other.copy(uuid = primary.uuid?.lowercase())))
        check(duplicated.size == 2 && duplicated.all { it.endpoint.volumeUuid == null && it.id.startsWith("removable:path:") })
        val invalid = RemovableVolumePolicy.discover(listOf(primary.copy(uuid = "bad/uuid"))).single()
        check(invalid.endpoint.volumeUuid == null)
        check(invalid.endpoint.kind == RemovableKind.Unknown && invalid.endpoint.route == StorageRoute.Native)
    }

    fun mountedStatePrecedence() {
        fun result(a: RemovableMountObservation, b: RemovableMountObservation) = RemovableVolumePolicy.discover(listOf(a, b)).single()
        check(result(primary.copy(state = VolumeMountState.Unavailable), fallback).state == VolumeMountState.Unavailable)
        check(result(primary.copy(state = VolumeMountState.ReadOnly), fallback).state == VolumeMountState.ReadOnly)
        check(result(primary, fallback.copy(uuid = "replacement")).state == VolumeMountState.Unavailable)
        check(result(primary, primary.copy(state = VolumeMountState.ReadOnly)).state == VolumeMountState.Unavailable)
        check(RemovableVolumePolicy.discover(listOf(fallback)).single().state == VolumeMountState.ReadWrite)
        check(RemovableVolumePolicy.discover(listOf(fallback.copy(state = VolumeMountState.Unavailable))).single().state == VolumeMountState.Unavailable)
    }

    private fun entry(row: RemovableMountObservation, rootFallback: Boolean = true): StorageCatalogEntry {
        val mount = RemovableVolumePolicy.discover(listOf(row)).single()
        return StorageCatalogEntry(mount.label, StorageCapabilityDiscovery.local(mount.endpoint, true, null,
            LocalStorageObservation(mounted = mount.state != VolumeMountState.Unavailable, readOnlyMount = mount.state == VolumeMountState.ReadOnly), rootFallbackAvailable = rootFallback))
    }

    fun disconnectAndReplacement() {
        val first = entry(primary)
        val disconnected = RemovableVolumePolicy.reconcileCatalog(listOf(first), emptyList()).single()
        check(disconnected.endpoint == first.endpoint)
        check(disconnected.capabilities.all().values.all { it.state == CapabilityState.Unavailable })
        check(!RemovableVolumePolicy.usable(disconnected, false))
        check(!RemovableVolumePolicy.sameAccess(first, disconnected))
        val replacement = entry(primary.copy(uuid = "4567"))
        check(!RemovableVolumePolicy.sameAccess(first, replacement))
        check(RemovableVolumePolicy.reconcileCatalog(listOf(disconnected), listOf(replacement)) == listOf(replacement))
        check(RemovableVolumePolicy.sameAccess(first, entry(primary.copy(label = "Different label"))))
        check(RemovableVolumePolicy.containingMount("$ROOT/child", listOf(first)) == first)
        check(RemovableVolumePolicy.containingMount("/storage//1234-ABCD/./child", listOf(first)) == first)
        check(RemovableVolumePolicy.containingMount("${ROOT}other/child", listOf(first)) == null)
    }

    fun pickerAccessAndStaleListing() {
        val writable = entry(primary)
        val readOnly = entry(primary.copy(state = VolumeMountState.ReadOnly))
        val gone = entry(primary.copy(state = VolumeMountState.Unavailable))
        val source = FilesystemSelectionTarget.BackupSource
        val dest = FilesystemSelectionTarget.BackupDestination
        val child = FilesystemBrowserEntry("$ROOT/data", "data", FilesystemEntryKind.File)
        val state = FilesystemBrowserUiState(open = true, target = source, currentPath = ROOT, entries = listOf(child), listedPath = ROOT, storageCatalog = listOf(writable), requestId = "volume-1")
        check(state.storageEndpoint == writable.endpoint && state.canUseCurrentFolder && state.canSelect(child.path, false))
        check(!state.copy(catalogRefreshing = true).canUseCurrentFolder && !state.copy(catalogRefreshing = true).canSelect(child.path, false))
        check(!state.copy(volumeVerificationPending = true).canUseCurrentFolder && !state.copy(volumeVerificationPending = true).canSelect(child.path, false))
        check(state.copy(storageCatalog = listOf(readOnly)).canUseCurrentFolder)
        check(!state.copy(target = dest, storageCatalog = listOf(readOnly)).canUseCurrentFolder)
        check(!state.copy(storageCatalog = listOf(gone)).canUseCurrentFolder && !state.copy(storageCatalog = listOf(gone)).canSelect(child.path, false))
        check(StoragePickerPolicy.catalogChoices(source, listOf(readOnly), null).single().enabled)
        check(!StoragePickerPolicy.catalogChoices(dest, listOf(readOnly), null).single().enabled)
        check(!StoragePickerPolicy.catalogChoices(source, listOf(gone), null).single().enabled)
        check(!RemovableVolumePolicy.sameAccess(writable, readOnly))
        check(StoragePickerPolicy.selectionIssue(source, "/storage//1234-ABCD/./child", null, listOf(gone)) != null)
    }

    @JvmStatic fun main(args: Array<String>) {
        RootFallbackBehaviorCases.main(args)
        publicMountsAndLegacyPaths(); identitiesAndOrdering(); mountedStatePrecedence(); disconnectAndReplacement(); pickerAccessAndStaleListing()
        println("STG07 removable mount discovery and picker behavior: 5 groups PASS")
    }
}
