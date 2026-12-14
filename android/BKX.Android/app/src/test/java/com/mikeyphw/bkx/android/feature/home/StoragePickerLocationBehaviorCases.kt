package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

internal object StoragePickerLocationBehaviorCases {
    private val root = "/storage/emulated/0"
    private val usb = "/storage/ABCD-1234"
    private val available = CapabilityAssessment(CapabilityState.Available, "observed")
    private val unavailable = CapabilityAssessment(CapabilityState.Unavailable, "not mounted")
    private fun entry(label: String, endpoint: StorageEndpoint, blocked: Boolean = false): StorageCatalogEntry =
        StorageCatalogEntry(label, StorageCapabilityReport(endpoint, mapOf(
            StorageCapability.List to if (blocked) unavailable else available,
            StorageCapability.Read to available, StorageCapability.FreeSpace to available,
            StorageCapability.FileSizeLimit to available,
        ), freeBytes = 2048, maxFileBytes = 4294967295L))
    private fun state(path: String, entries: List<StorageCatalogEntry>, target: FilesystemSelectionTarget = FilesystemSelectionTarget.TransferSource) =
        FilesystemBrowserUiState(open = true, target = target, currentPath = path, listedPath = path, storageCatalog = entries)

    fun exactCatalogAndGroups() {
        val catalog = listOf(
            entry("Internal", StorageEndpoint.NativePath(root)),
            entry("USB", StorageEndpoint.RemovableVolume(usb, "abcd")),
            entry("Disconnected", StorageEndpoint.RemovableVolume("/storage/FFFF-0000", "ffff"), true),
            entry("Root", StorageEndpoint.PrivilegedPath("/data")),
            entry("Remote", StorageEndpoint.Rclone("rclone://backup/")),
            entry("Granted", StorageEndpoint.SafTree("content://provider/tree/opaque")),
        )
        val s = state("$root/Documents", catalog)
        val items = StoragePickerLocationPolicy.items(s, true)
        check(items.map { it.choice } == s.choices)
        check(items.map { it.section }.toSet() == StorageLocationSection.entries.toSet())
        check(items.single { it.current }.label == "Internal")
        check(!items.single { it.label == "Disconnected" }.enabled)
        check(items.single { it.label == "Disconnected" }.details.none { it.contains("free space") })
        check(items.single { it.label == "USB" }.details.contains("Observed free space: 2.0 KiB"))
        check(!StoragePickerLocationPolicy.items(s, false).single { it.label == "Granted" }.enabled)
        check(items.single { it.label == "Granted" }.details.none { it.contains("content://") })
        check(StoragePickerLocationPolicy.items(s.copy(target = FilesystemSelectionTarget.RepositoryRemote), true).all { it.section == StorageLocationSection.Remote })
    }

    fun currentIdentityAndFreshness() {
        val catalog = listOf(entry("Internal", StorageEndpoint.NativePath(root)), entry("Documents", StorageEndpoint.NativePath("$root/Documents")),
            entry("USB", StorageEndpoint.RemovableVolume(usb, "abcd")))
        val s = state("$root/Documents/a", catalog)
        check(StoragePickerLocationPolicy.items(s, true).single { it.current }.label == "Documents")
        check(StoragePickerLocationPolicy.items(s.copy(currentPath = "$root/DocumentsOther", listedPath = "$root/DocumentsOther"), true).single { it.current }.label == "Internal")
        check(StoragePickerLocationPolicy.items(s.copy(loading = true), true).none { it.current })
        check(StoragePickerLocationPolicy.items(s.copy(listedPath = root), true).none { it.current })
        val mounted = state("$usb/a", catalog)
        check(StoragePickerLocationPolicy.items(mounted, true).single { it.current }.label == "USB")
        for (stale in listOf(mounted.copy(catalogRefreshing = true), mounted.copy(volumeVerificationPending = true))) {
            val row = StoragePickerLocationPolicy.items(stale, true).single { it.label == "USB" }
            check(!row.current && !row.enabled && row.details.none { it.contains("free space") })
        }
        check(StoragePickerLocationPolicy.items(mounted.copy(storageCatalog = catalog.dropLast(1)), true).none { it.current })
        val duplicate = catalog + entry("Conflicting", StorageEndpoint.PrivilegedPath("$root/Documents"))
        check(StoragePickerLocationPolicy.items(s.copy(storageCatalog = duplicate), true).none { it.current })
    }

    fun remoteAndDestinationLimits() {
        val remote = entry("Remote", StorageEndpoint.Rclone("rclone://backup/a%2Fb"))
        val volume = entry("USB", StorageEndpoint.RemovableVolume(usb, "abcd"))
        check(StoragePickerLocationPolicy.items(state("rclone://backup/a%2Fb/c", listOf(remote)), true).single().current)
        check(!StoragePickerLocationPolicy.items(state("rclone://backup/a/b/c", listOf(remote)), true).single().current)
        val target = FilesystemSelectionTarget.BackupArchiveDestination
        val s = state(usb, listOf(volume), target)
        check(StoragePickerLocationPolicy.items(s, true).single().details.contains("Maximum file: 4294967295 bytes"))
        val unknown = volume.copy(capabilities = StorageCapabilityReport(volume.endpoint))
        check(StoragePickerLocationPolicy.items(s.copy(storageCatalog = listOf(unknown)), true).single().details.contains("File size limit unknown"))
    }

    @JvmStatic fun main(args: Array<String>) {
        exactCatalogAndGroups()
        currentIdentityAndFreshness()
        remoteAndDestinationLimits()
        println("STGUI03 location selection behavior: PASS (3 groups)")
    }
}
