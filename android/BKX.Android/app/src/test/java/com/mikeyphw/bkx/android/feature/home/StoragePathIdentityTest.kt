package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Test

class StoragePathIdentityTest {
    private val root = "/storage/emulated/0/Pictures"
    private val alias = "/sdcard/Pictures"
    private val photo = FilesystemBrowserEntry("$root/a.jpg", "a.jpg", FilesystemEntryKind.File, 16, 1000)
    private fun state(path: String = alias, entries: List<FilesystemBrowserEntry> = listOf(photo)) =
        FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = path, listedPath = path, requestId = "request", entries = entries)

    @Test fun nativeAliasesPreserveRawPathsAndCase() {
        for (a in StoragePathIdentity.primaryRoots) for (b in StoragePathIdentity.primaryRoots) {
            check(StoragePathIdentity.same("$a/Pictures/a.jpg", "$b/Pictures/a.jpg"))
            check(StoragePathIdentity.nativeChildOf("$a/Pictures/a.jpg", "$b/Pictures"))
        }
        for (bad in listOf("/sdcardx/Pictures/a.jpg", "/storage/emulated/10/Pictures/a.jpg", "/sdcard/Pictures/A.jpg",
            "/sdcard/Pictures/../Pictures/a.jpg", "/sdcard//Pictures/a.jpg", "/SDCARD/Pictures/a.jpg",
            "/storage/ABCD/Pictures/a.jpg", "/mnt/media_rw/ABCD/Pictures/a.jpg", "rclone://remote/Pictures/a.jpg",
            "content://provider/Pictures/a.jpg")) {
            check(!StoragePathIdentity.same(photo.path, bad))
        }
        check(!StoragePathIdentity.same("/sdcard/Android/data/pkg/a", "/storage/emulated/0/Android/data/pkg/a"))
        check(!StoragePathIdentity.nativeChildOf("$root/sub/a.jpg", alias))
        check(StoragePathIdentity.nativeChildOf(photo.path, "$alias/"))
        check(!StoragePathIdentity.nativeChildOf(photo.path, "$alias/../Pictures"))
    }

    @Test fun aliasListingAdmitsBasketAndPreviewButRetainsExactRow() {
        val browser = state()
        val draft = BackupPlanDraft()
        check(NativeBackupBatchPolicy.eligible(browser, draft, photo))
        check(StorageThumbnailPolicy.candidate(photo, browser)?.path == photo.path)
        check(browser.uniqueEntry("$alias/a.jpg") == null)
        check(!browser.canSelect("$alias/a.jpg", false))
        val batch = NativeBackupBatch(browser.requestId, browser.currentPath, browser.showHidden, listOf(photo))
        val next = NativeBackupBatchPolicy.applyVerifiedBasket(browser, draft, batch, listOf(photo.copy(path = "$alias/a.jpg")))
        check(next.filesystemSources == listOf(photo.path))
        check(!NativeBackupBatchPolicy.eligible(browser, next, photo))
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(browser, draft, batch,
            listOf(photo.copy(path = "$alias/a.jpg", sizeBytes = 17))) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(browser, draft, batch,
            listOf(photo.copy(path = "$alias/other.jpg"))) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(browser, draft, batch.copy(directory = root)) }.isFailure)
    }

    @Test fun duplicateAliasRowsAreRejectedAcrossAndWithinPages() {
        val other = photo.copy(path = "$alias/a.jpg")
        check(FilesystemPaginationPolicy.merge(listOf(photo), listOf(other)) == null)
        check(FilesystemPaginationPolicy.merge(emptyList(), listOf(photo, other)) == null)
        val browser = state(entries = listOf(photo, other))
        for (entry in browser.entries) {
            check(browser.uniqueEntry(entry.path) == null)
            check(!browser.canSelect(entry.path, false))
            check(!NativeBackupBatchPolicy.eligible(browser, BackupPlanDraft(), entry))
            check(StorageThumbnailPolicy.candidate(entry, browser) == null)
        }
        check(FilesystemPaginationPolicy.merge(listOf(photo), listOf(photo.copy(path = "$alias/A.jpg")))?.size == 2)
    }

    @Test fun historyUsesEquivalentNativeReferencesNotEquivalentRequestIds() {
        val first = StorageLocationRef(StorageLocationKind.Local, root)
        val equivalent = StorageLocationRef(StorageLocationKind.Local, alias)
        val second = StorageLocationRef(StorageLocationKind.Local, "$root/sub")
        val history = StorageNavigationHistory().record(first).record(second)
        val request = requireNotNull(history.back(state(second.identity)))
        val moved = history.arrived(request, equivalent)
        check(moved.cursor == 0 && moved.record(equivalent) == moved)
        check(moved.forward(state(alias))?.ref == second)
        check(!history.admits(state(second.identity).copy(requestId = "other"), request))
        check(runCatching { history.arrived(request, second) }.isFailure)
        val crumbs = StoragePickerNavigationPolicy.resolve(state()).breadcrumbs
        check(crumbs.first().path == "/sdcard" && crumbs.last().path == alias)
    }

    @Test fun catalogAliasCannotBypassUnavailableObservation() {
        val ref = StorageLocationRef(StorageLocationKind.Local, alias)
        val row = StorageCatalogEntry("Primary", StorageCapabilityReport(StorageEndpoint.NativePath("/storage/emulated/0"),
            mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Unavailable, "unavailable"))))
        check(StorageNavigationHistory.resolve(ref, FilesystemSelectionTarget.BackupSource, listOf(row), null).status == LocationStatus.LocalUnavailable)
        val ready = row.copy(capabilities = StorageCapabilityReport(StorageEndpoint.NativePath("/storage/emulated/0"),
            mapOf(StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "available"))))
        check(StorageNavigationHistory.resolve(ref, FilesystemSelectionTarget.BackupSource, listOf(ready), null).path == alias)
        val aliasRow = ready.copy(capabilities = StorageCapabilityReport(StorageEndpoint.NativePath("/sdcard"), emptyMap()))
        check(StorageNavigationHistory.resolve(ref, FilesystemSelectionTarget.BackupSource, listOf(ready, aliasRow), null).status == LocationStatus.Unknown)
    }

    @Test fun continuationMarkerMustAgreeWithCountsAndCompleteSummary() {
        fun parse(summary: String, count: Int, offset: Int = 0, previous: Int? = null) =
            FilesystemPaginationPolicy.page(offset, count, summary, previous)
        check(parse("Listed 500 of 500 remote entries.", 500)?.nextOffset == null)
        check(parse("Listed 500 of 501 remote entries. More entries are available.", 500)?.nextOffset == 500)
        check(parse("Listed 1 of 501 entries in /sdcard/Pictures.", 1, 500, 501)?.total == 501)
        for (bad in listOf("Listed 500 of 500 remote entries. More entries are available.",
            "Listed 500 of 500 entries in /sdcard. More entries are available.",
            "Listed 500 of 500 remote entries. Unexpected text.", "Listed 500 of 500 entries in .",
            "Listed 500 of 500 entries in /sdcard")) check(parse(bad, 500) == null)
        check(parse("Listed 500 of 501 remote entries.", 500) == null)
        check(parse("Listed 1 of 501 remote entries. More entries are available.", 1, 500, 501) == null)
    }

    @Test fun nativeDirectoryNameCannotMasqueradeAsContinuationMarker() {
        val name = "Pictures. More entries are available"
        val requested = "/sdcard/$name/"
        val reported = "/storage/emulated/0/$name"
        val complete = "Listed 500 of 500 entries in $reported."
        val intermediate = "Listed 500 of 501 entries in $reported."
        val marker = " More entries are available."
        check(FilesystemPaginationPolicy.page(0, 500, complete, null, requested)?.total == 500)
        check(FilesystemPaginationPolicy.page(0, 500, complete + marker, null, requested) == null)
        check(FilesystemPaginationPolicy.page(0, 500, intermediate, null, requested) == null)
        check(FilesystemPaginationPolicy.page(0, 500, intermediate + marker, null, requested)?.nextOffset == 500)
        check(FilesystemPaginationPolicy.page(0, 500, "Listed 500 of 500 remote entries.", null, root) == null)
        check(FilesystemPaginationPolicy.page(0, 500, "Listed 500 of 500 entries in $root.", null, "rclone://remote/") == null)
    }

    @Test fun structuredPaginationDoesNotInterpretDirectoryNamesOrSummary() {
        val requested = "/sdcard/link"
        val resolved = "/storage/emulated/0/actual. More entries are available"
        val metadata = StructuredDirectoryPage(1, requested, resolved, "native", "snapshot", "", true,
            500, 500, 0, 500, 501, true)
        fun read(value: StructuredDirectoryPage, prior: Int? = null, priorPath: String? = null) =
            FilesystemPaginationPolicy.readPage(value.offset, value.returned, "arbitrary translated display text", prior,
                requested, true, "snapshot", null, priorPath, value)
        check(read(metadata)?.nextOffset == 500)
        check(read(metadata)?.resolvedPath == resolved)
        check(read(metadata.copy(offset = 500, returned = 1, hasMore = false), 501, resolved)?.nextOffset == null)
        check(read(metadata.copy(total = 500, hasMore = false))?.total == 500)
        check(read(metadata.copy(total = 0, returned = 0, hasMore = false))?.total == 0)
        for (bad in listOf(metadata.copy(version = 3), metadata.copy(requestedPath = "/other"), metadata.copy(resolvedPath = "relative"),
            metadata.copy(route = "remote"), metadata.copy(snapshotId = "other"), metadata.copy(mountIdentity = "other"),
            metadata.copy(showHidden = false), metadata.copy(requestedLimit = 1000), metadata.copy(effectiveLimit = 1000),
            metadata.copy(total = 500), metadata.copy(returned = 499), metadata.copy(hasMore = false))) check(read(bad) == null)
        val next = metadata.copy(offset = 500, returned = 1, hasMore = false)
        check(read(next.copy(resolvedPath = "/new-target"), 501, resolved) == null)
        check(read(next, 501, null) == null)
        check(FilesystemPaginationPolicy.readPage(500, 1, "Listed 1 of 501 entries in $resolved.", 501,
            requested, true, "snapshot", null, resolved, null) == null)
        check(FilesystemPaginationPolicy.readPage(0, 500, "Listed 500 of 501 entries in $resolved.", null,
            requested, true, "snapshot", null, null, null) == null)
    }

    @Test fun structuredRemoteAndPrivilegedPagesRetainExactRouteBinding() {
        val remote = "rclone://remote/folder"
        val meta = StructuredDirectoryPage(1, remote, remote, "remote", "snap", "", false, 500, 500, 0, 0, 0, false)
        check(FilesystemPaginationPolicy.readPage(0, 0, "", null, remote, false, "snap", null, null, meta)?.total == 0)
        check(FilesystemPaginationPolicy.readPage(0, 0, "", null, remote, false, "snap", null, null, meta.copy(resolvedPath = remote + "/other")) == null)
        val privileged = "/mnt/media_rw/ABCD/folder"
        val mount = meta.copy(requestedPath = privileged, resolvedPath = privileged, route = "privileged", snapshotId = "", mountIdentity = "identity")
        check(FilesystemPaginationPolicy.readPage(0, 0, "", null, privileged, false, null, "identity", null, mount)?.total == 0)
        check(FilesystemPaginationPolicy.readPage(0, 0, "", null, privileged, false, null, "other", null, mount) == null)
    }

    @Test fun structuredListingUsesObservedParentWithoutInventingAliasAuthority() {
        val otherUser = "/storage/emulated/10/Pictures"
        val browser = state().copy(listingResolvedPath = otherUser)
        check(!NativeBackupBatchPolicy.eligible(browser, BackupPlanDraft(), photo))
        check(StorageThumbnailPolicy.candidate(photo, browser) == null)
        val canonical = state().copy(listingResolvedPath = root)
        check(NativeBackupBatchPolicy.eligible(canonical, BackupPlanDraft(), photo))
        check(StorageThumbnailPolicy.candidate(photo, canonical)?.path == photo.path)
        val unknownAlias = state("/storage/emulated/0/link").copy(listingResolvedPath = root)
        check(NativeBackupBatchPolicy.eligible(unknownAlias, BackupPlanDraft(), photo))
        check(StorageThumbnailPolicy.candidate(photo, unknownAlias)?.path == photo.path)
        // A resolved directory is a listing observation, not a global alias key.
        check(!StoragePathIdentity.same(unknownAlias.currentPath, root))
    }
}
