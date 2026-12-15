package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI

internal object StoragePickerNavigationBehaviorCases {
    private fun state(path: String, target: FilesystemSelectionTarget = FilesystemSelectionTarget.BackupSource) =
        FilesystemBrowserUiState(open = true, target = target, currentPath = path, listedPath = path)

    private fun paths(state: FilesystemBrowserUiState) = StoragePickerNavigationPolicy.resolve(state).breadcrumbs.map { it.path }

    fun internalAndExactPaths() {
        val root = "/storage/emulated/0"
        val current = "$root/Documents/Tax 2026/"
        val route = StoragePickerNavigationPolicy.resolve(state(current))
        check(route.breadcrumbs.map { it.path } == listOf(root, "$root/Documents", current))
        check(route.breadcrumbs.first().label == "Internal storage")
        check(route.parent == "$root/Documents")
        for (alias in listOf(root, "/sdcard", "/storage/self/primary")) {
            check(StoragePickerNavigationPolicy.resolve(state(alias)).parent == null)
            check(paths(state("$alias/a")) == listOf(alias, "$alias/a"))
        }
        check(paths(state("/data/data/com.termux/files")) == listOf("/", "/data", "/data/data", "/data/data/com.termux", "/data/data/com.termux/files"))
        check(paths(state("")) == emptyList<String>())
        check(paths(state("content://provider/tree/opaque")) == listOf("content://provider/tree/opaque"))
    }

    fun remoteScopeAndRawIdentity() {
        val target = FilesystemSelectionTarget.TransferSource
        val raw = "rclone://backup/2026%20files/a%2Fb/child"
        check(paths(state(raw, target)) == listOf("rclone://backup/", "rclone://backup/2026%20files", "rclone://backup/2026%20files/a%2Fb", raw))
        check(paths(state("rclone://backup", target)) == listOf("rclone://backup"))
        val managed = state("$BKX_GOOGLE_DRIVE_ROOT_URI/Folder/leaf", FilesystemSelectionTarget.RepositoryManagedDrive).copy(boundary = BKX_GOOGLE_DRIVE_ROOT_URI)
        check(paths(managed) == listOf(BKX_GOOGLE_DRIVE_ROOT_URI, "$BKX_GOOGLE_DRIVE_ROOT_URI/Folder", managed.currentPath))
        check(StoragePickerNavigationPolicy.resolve(managed.copy(currentPath = BKX_GOOGLE_DRIVE_ROOT_URI)).parent == null)
        check(paths(managed.copy(currentPath = "$BKX_GOOGLE_DRIVE_ROOT_URI/a%2Fb")) == listOf("$BKX_GOOGLE_DRIVE_ROOT_URI/a%2Fb"))
        check(paths(state("rclone://backup/../bad", target)) == listOf("rclone://backup/../bad"))
        check(paths(state("rclone://backup/folder", FilesystemSelectionTarget.BackupSource)) == listOf("rclone://backup/folder"))
        check(paths(state("rclone://backup/a//b", target)) == listOf("rclone://backup/a//b"))
    }

    fun removableRoutesDoNotEscapeOrGuess() {
        val root = "/storage/ABCD-1234"
        val endpoint = StorageEndpoint.RemovableVolume(root, "abcd-1234")
        val entry = StorageCatalogEntry("USB drive", StorageCapabilityReport(endpoint, mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"))))
        val active = state("$root/a/b").copy(storageCatalog = listOf(entry))
        check(paths(active) == listOf(root, "$root/a", "$root/a/b"))
        check(StoragePickerNavigationPolicy.resolve(active.copy(currentPath = root)).parent == null)
        check(paths(active.copy(storageCatalog = emptyList())) == listOf(active.currentPath))
        check(paths(active.copy(catalogRefreshing = true)) == listOf(active.currentPath))
        check(paths(active.copy(volumeVerificationPending = true)) == listOf(active.currentPath))
        check(paths(active.copy(storageCatalog = RemovableVolumePolicy.reconcileCatalog(listOf(entry), emptyList()))) == listOf(active.currentPath))
        val privilegedRoot = "/mnt/media_rw/ABCD-1234"
        val privileged = StorageEndpoint.RemovableVolume(privilegedRoot, null, privileged = true, mountIdentity = "a".repeat(64))
        val privilegedEntry = StorageCatalogEntry("Privileged USB", StorageCapabilityReport(privileged, mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"))))
        val mounted = state("$privilegedRoot/a").copy(storageCatalog = listOf(privilegedEntry))
        check(paths(mounted) == listOf(privilegedRoot, "$privilegedRoot/a"))
        check(StoragePickerNavigationPolicy.resolve(mounted.copy(currentPath = privilegedRoot)).parent == null)
        check(paths(mounted.copy(storageCatalog = emptyList())) == listOf(mounted.currentPath))
    }

    @JvmStatic fun main(args: Array<String>) {
        internalAndExactPaths()
        remoteScopeAndRawIdentity()
        removableRoutesDoNotEscapeOrGuess()
        println("STGUI02 navigation behavior: PASS (3 groups)")
    }
}
