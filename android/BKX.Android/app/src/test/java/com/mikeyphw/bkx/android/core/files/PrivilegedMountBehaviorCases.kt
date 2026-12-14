package com.mikeyphw.bkx.android.core.files

object PrivilegedMountBehaviorCases {
    private const val ROOT = "/mnt/media_rw/Card One"
    private val row = PrivilegedMountObservation(ROOT, "a".repeat(64), "rw", "exfat")
    private fun catalog(vararg rows: PrivilegedMountObservation) = RemovableVolumePolicy.privilegedCatalog(rows.toList(), true)

    fun discoveryScopeAndRootGate() {
        check(RemovableVolumePolicy.privilegedCatalog(listOf(row), false).isEmpty())
        val entry = catalog(row).single()
        val endpoint = entry.endpoint as StorageEndpoint.RemovableVolume
        check(endpoint.route == StorageRoute.Root && endpoint.mountIdentity == row.identity && endpoint.volumeUuid == null)
        check(RemovableVolumePolicy.isObservedVolumePath("$ROOT/folder"))
        check(!RemovableVolumePolicy.isPublicVolumePath(ROOT))
        listOf("/mnt/media_rw", "$ROOT/child", "/mnt/media_rw/..", "/mnt/media_rw/bad\\name", "/storage/1234", "/dev/block/sda").forEach {
            check(catalog(row.copy(path = it)).isEmpty())
        }
        check(catalog(row.copy(filesystem = "tmpfs")).isEmpty())
        check(catalog(row.copy(access = "unknown")).isEmpty())
        check(catalog(row.copy(identity = "bad")).isEmpty())
        check(catalog(row, row.copy(identity = "b".repeat(64))).isEmpty())
        check(catalog(row, row.copy(path = "/mnt/media_rw/Another")).isEmpty())
        check(catalog(row, row.copy(path = "/mnt/media_rw/Another", identity = "b".repeat(64))).size == 2)
    }

    fun mountIdentityAndStaleSelection() {
        val first = catalog(row).single()
        val replacement = catalog(row.copy(identity = "b".repeat(64))).single()
        val disconnected = RemovableVolumePolicy.reconcileCatalog(listOf(first), emptyList()).single()
        check(!RemovableVolumePolicy.sameAccess(first, replacement))
        check(!RemovableVolumePolicy.sameAccess(first, disconnected))
        check(!RemovableVolumePolicy.usable(disconnected, false))
        check(RemovableVolumePolicy.containingMount("$ROOT/dir", listOf(first)) == first)
        check(RemovableVolumePolicy.containingMount("${ROOT}other/dir", listOf(first)) == null)
        val source = FilesystemSelectionTarget.BackupSource
        val child = FilesystemBrowserEntry("$ROOT/file", "file", FilesystemEntryKind.File)
        val state = FilesystemBrowserUiState(open = true, target = source, currentPath = ROOT, entries = listOf(child), listedPath = ROOT, storageCatalog = listOf(first), requestId = "mount")
        check(state.storageEndpoint == first.endpoint && state.canUseCurrentFolder && state.canSelect(child.path, false))
        check(!state.copy(storageCatalog = emptyList()).canUseCurrentFolder)
        check(!state.copy(storageCatalog = listOf(disconnected)).canSelect(child.path, false))
        check(!state.copy(volumeVerificationPending = true).canSelect(child.path, false))
        check(StoragePickerPolicy.selectionIssue(source, "/mnt/media_rw/unknown/folder", null, listOf(first)) != null)
    }

    fun readOnlyDestinationGate() {
        val readOnly = catalog(row.copy(access = "ro")).single()
        val writable = catalog(row).single()
        check(!RemovableVolumePolicy.sameAccess(readOnly, writable))
        check(RemovableVolumePolicy.usable(readOnly, false) && !RemovableVolumePolicy.usable(readOnly, true))
        check(StoragePickerPolicy.catalogChoices(FilesystemSelectionTarget.BackupSource, listOf(readOnly), null).single().enabled)
        check(!StoragePickerPolicy.catalogChoices(FilesystemSelectionTarget.BackupDestination, listOf(readOnly), null).single().enabled)
        check(StoragePickerPolicy.selectionIssue(FilesystemSelectionTarget.BackupDestination, "$ROOT/folder", null, listOf(readOnly)) != null)
        check(StoragePickerPolicy.selectionIssue(FilesystemSelectionTarget.BackupDestination, "$ROOT/folder", null, listOf(writable)) == null)
    }

    fun filesystemLimitTruthfulness() {
        val fat = catalog(row.copy(filesystem = "vfat", freeBytes = 8_000_000_000L)).single()
        check(fat.capabilities.maxFileBytes == 4_294_967_295L)
        check(fat.capabilities[StorageCapability.FileSizeLimit].state == CapabilityState.Available)
        check(fat.capabilities[StorageCapability.PreserveMetadata].state == CapabilityState.Unavailable)
        check(fat.capabilities.freeBytes == 8_000_000_000L)
        val exfat = catalog(row.copy(filesystem = "exfat")).single()
        check(exfat.capabilities.maxFileBytes == null)
        check(exfat.capabilities[StorageCapability.PreserveMetadata].state == CapabilityState.Unavailable)
        val fuse = catalog(row.copy(filesystem = "fuseblk")).single()
        check(fuse.capabilities[StorageCapability.FileSizeLimit].state == CapabilityState.Unknown)
        check(StoragePickerPolicy.catalogChoices(FilesystemSelectionTarget.BackupDestination,listOf(fat),null).single().label.contains("4294967295"))
        check(StoragePickerPolicy.catalogChoices(FilesystemSelectionTarget.BackupDestination,listOf(fuse),null).single().label.contains("file limit unknown"))
        val disconnected = RemovableVolumePolicy.reconcileCatalog(listOf(fat),emptyList()).single()
        check(disconnected.capabilities.maxFileBytes == null && disconnected.capabilities.freeBytes == null)
    }

    @JvmStatic fun main(args: Array<String>) {
        RemovableVolumeBehaviorCases.main(args)
        discoveryScopeAndRootGate(); mountIdentityAndStaleSelection(); readOnlyDestinationGate()
        println("STG08 privileged mount policy and picker: 3 groups PASS")
        filesystemLimitTruthfulness()
        println("STG10 filesystem limit truthfulness: 1 group PASS")
    }
}
