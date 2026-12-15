package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI
import org.junit.Test

class StorageNavigationHistoryTest {
    private val root = "/storage/emulated/0"
    private fun ref(path: String) = StorageLocationRef(StorageLocationKind.Local, "$root/$path")
    private fun state(path: String, history: StorageNavigationHistory, id: String = "request-a") =
        FilesystemBrowserUiState(open = true, requestId = id, target = FilesystemSelectionTarget.BackupSource,
            currentPath = path, listedPath = path, navigationHistory = history)

    @Test fun backForwardAndBranching() {
        val a = ref("A"); val b = ref("B"); val c = ref("C"); val d = ref("D")
        val history = StorageNavigationHistory().record(a).record(b).record(c)
        val back = requireNotNull(history.back(state(c.identity, history)))
        check(back.ref == b && back.index == 1)
        val moved = history.arrived(back, b)
        check(moved.entries == history.entries && moved.cursor == 1)
        check(moved.forward(state(b.identity, moved))?.ref == c)
        check(moved.record(d).entries == listOf(a, b, d))
        check(moved.record(b) == moved) // Refresh, hidden toggle or repeat listing.
        check(history.forward(state(c.identity, history)) == null)
    }

    @Test fun failedOrUntrackedNavigationRetainsLastConfirmed() {
        val a = ref("A"); val b = ref("B")
        val history = StorageNavigationHistory().record(a).record(b)
        val failed = state("$root/missing", history).copy(error = "unavailable", listedPath = null)
        check(history.back(failed)?.ref == b)
        check(history.forward(failed) == null)
        val atA = history.arrived(requireNotNull(history.back(state(b.identity, history))), a)
        check(atA.record(null).entries == listOf(a))
        check(atA.record(null).back(state("$root/unknown", atA.record(null)))?.ref == a)
        check(runCatching { history.arrived(StorageHistoryRequest("request-a", 0, a), b) }.isFailure)
    }

    @Test fun requestBindingAndBusyFences() {
        val a = ref("A"); val b = ref("B")
        val history = StorageNavigationHistory().record(a).record(b)
        val browser = state(b.identity, history)
        val request = requireNotNull(history.back(browser))
        check(history.admits(browser, request))
        check(!history.admits(browser.copy(requestId = "request-b"), request))
        check(!history.admits(browser.copy(open = false), request))
        check(!history.admits(browser.copy(catalogRefreshing = true), request))
        check(!history.admits(browser.copy(volumeVerificationPending = true), request))
        check(!history.admits(browser.copy(basketVerificationPending = true), request))
        check(!history.admits(browser, request.copy(index = 1)))
        check(StorageNavigationHistory().back(browser) == null)
    }

    @Test fun boundedHistoryAndRevisits() {
        var history = StorageNavigationHistory()
        repeat(70) { history = history.record(ref("$it")) }
        check(history.entries.size == StorageNavigationHistory.LIMIT)
        check(history.entries.first() == ref("38"))
        check(history.cursor == 31)
        history = history.record(ref("40"))
        check(history.entries.last() == ref("40") && history.entries.count { it == ref("40") } == 2)
        check(runCatching { StorageNavigationHistory(List(33) { ref("$it") }, 32) }.isFailure)
    }

    @Test fun volumeReopenUsesUuidNotMountPath() {
        fun volume(path: String, uuid: String) = StorageCatalogEntry("USB", StorageCapabilityReport(
            StorageEndpoint.RemovableVolume(path, uuid), mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"))))
        val oldRoot = "/storage/ABCD-1234"; val newRoot = "/storage/DCBA-4321"
        val old = volume(oldRoot, "abcd-1234")
        val browser = state("$oldRoot/folder", StorageNavigationHistory()).copy(storageCatalog = listOf(old), storageLibraryCatalog = listOf(old))
        val captured = requireNotNull(StorageNavigationHistory.reference(browser, browser.currentPath))
        check(captured.kind == StorageLocationKind.Volume)
        val replacement = volume(oldRoot, "different")
        val moved = volume(newRoot, "abcd-1234")
        check(StorageNavigationHistory.resolve(captured, FilesystemSelectionTarget.BackupSource, listOf(replacement), null).status == LocationStatus.VolumeUnavailable)
        check(StorageNavigationHistory.resolve(captured, FilesystemSelectionTarget.BackupSource, listOf(moved, replacement), null).path == "$newRoot/folder")
        check(StorageNavigationHistory.resolve(captured, FilesystemSelectionTarget.BackupSource, listOf(old, moved), null).status == LocationStatus.VolumeUnavailable)
        check(StorageNavigationHistory.reference(browser.copy(catalogRefreshing = true), browser.currentPath) == null)
        check(StorageNavigationHistory.reference(browser.copy(storageLibraryCatalog = emptyList()), browser.currentPath) == null)
    }

    @Test fun transientProviderAndScopedPathsAreRejected() {
        val browser = state("$root/A", StorageNavigationHistory())
        check(StorageNavigationHistory.reference(browser, "$root/A") == ref("A"))
        check(StorageNavigationHistory.reference(browser, "/data/user/0/com.bkx/files/bkx/provider-staging/a") == null)
        check(StorageNavigationHistory.reference(browser, "content://test/tree/root") == null)
        check(StorageNavigationHistory.reference(browser, "$root/../escape") == null)
        check(StorageNavigationHistory.reference(browser, "rclone://backup/path") == null)
        val scoped = browser.copy(target = FilesystemSelectionTarget.RepositoryManagedDrive, boundary = BKX_GOOGLE_DRIVE_ROOT_URI)
        check(StorageNavigationHistory.reference(scoped, "$BKX_GOOGLE_DRIVE_ROOT_URI/Folder") != null)
        check(StorageNavigationHistory.reference(scoped, "rclone://other/Folder") == null)
        check(StorageNavigationHistory.reference(scoped, "$BKX_GOOGLE_DRIVE_ROOT_URI/a%2Fb") == null)
    }

    @Test fun remoteHistoryRechecksConfiguration() {
        val raw = "rclone://backup/a%20b/leaf"
        val browser = state(raw, StorageNavigationHistory()).copy(target = FilesystemSelectionTarget.TransferSource)
        val captured = requireNotNull(StorageNavigationHistory.reference(browser, raw))
        check(captured.identity == raw)
        val remote = StorageCatalogEntry("Backup", StorageCapabilityReport(StorageEndpoint.Rclone("rclone://backup/"),
            mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"))))
        check(StorageNavigationHistory.resolve(captured, FilesystemSelectionTarget.TransferSource, listOf(remote), null).path == raw)
        check(StorageNavigationHistory.resolve(captured, FilesystemSelectionTarget.TransferSource, emptyList(), null).status == LocationStatus.RemoteUnavailable)
    }
    @Test fun managedRootIsBrowseableButNotSelectable() {
        val target = FilesystemSelectionTarget.RepositoryManagedDrive
        val boundary = BKX_GOOGLE_DRIVE_ROOT_URI
        val browser = state(boundary, StorageNavigationHistory()).copy(target = target, boundary = boundary)
        val ref = requireNotNull(StorageNavigationHistory.reference(browser, boundary))
        val remote = StorageCatalogEntry("Managed", StorageCapabilityReport(StorageEndpoint.Rclone(boundary),
            mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"))))
        check(StoragePickerPolicy.selectionIssue(target, boundary, boundary, listOf(remote)) != null)
        check(StorageNavigationHistory.resolve(ref, target, listOf(remote), boundary).path == boundary)
        check(StorageNavigationHistory.resolve(ref, target, emptyList(), boundary).status == LocationStatus.RemoteUnavailable)
        check(StorageNavigationHistory.resolve(ref, target, listOf(remote), null).status == LocationStatus.Restricted)
    }

    @Test fun providerIdentityCannotEnterNavigationHistory() {
        val provider = StorageLocationRef(StorageLocationKind.ProviderTree, "content://provider/tree/root")
        check(runCatching { StorageNavigationHistory().record(provider) }.isFailure)
        check(StorageNavigationHistory.resolve(provider, FilesystemSelectionTarget.BackupSource, emptyList(), null).status == LocationStatus.Restricted)
    }

}
