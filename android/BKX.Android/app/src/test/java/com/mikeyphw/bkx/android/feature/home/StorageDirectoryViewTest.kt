package com.mikeyphw.bkx.android.feature.home
import org.junit.Test
import com.mikeyphw.bkx.android.core.files.*
class StorageDirectoryViewTest {
    @Test fun literalSearchAndPagination() = StorageDirectoryViewBehaviorCases.literalSearchAndPagination()
    @Test fun orderingAndFilters() = StorageDirectoryViewBehaviorCases.orderingAndFilters()
    @Test fun staleStateAndScrollIsolation() = StorageDirectoryViewBehaviorCases.staleStateAndScrollIsolation()
    @Test fun completeDirectoryAcrossPages() = StorageDirectoryViewBehaviorCases.completeDirectoryAcrossPages()
    @Test fun strictPaginationAndDuplicateRefusal() = StorageDirectoryViewBehaviorCases.strictPaginationAndDuplicateRefusal()
    @Test fun pageChunksRetainEarlierImmutableRowsAndRejectAliases() {
        fun row(i: Int, prefix: String = "/storage/emulated/0") = FilesystemBrowserEntry("$prefix/$i", "$i", FilesystemEntryKind.File)
        val first = requireNotNull(FilesystemPaginationPolicy.merge(emptyList(), (0 until 500).map { row(it) }))
        var checks = 0
        val next = requireNotNull(FilesystemPaginationPolicy.merge(first, (500 until 1000).map { row(it) }) { checks++ })
        check(checks == 500 && first.size == 500 && next.size == 1000)
        check(next[499] == row(499) && next[500] == row(500) && next.last() == row(999))
        check(FilesystemPaginationPolicy.merge(next, listOf(row(42, "/sdcard"))) == null)
        check(FilesystemBrowserUiState(entries = next).uniqueEntry(row(501).path) == row(501))
        check(FilesystemBrowserUiState(entries = next).uniqueEntry(row(501, "/sdcard").path) == null)
        check(first == (0 until 500).map { row(it) })
    }
    @Test fun pauseRestoresOnlyExactConfirmedContinuation() {
        val root = "/storage/emulated/0"
        val rows = (0 until 500).map { FilesystemBrowserEntry("$root/$it", "$it", FilesystemEntryKind.File) }
        val confirmed = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "picker", entries = rows, nextOffset = 500,
            listingTotal = 1000, listingRevision = 10, listingSnapshotId = "snap")
        val request = requireNotNull(confirmed.nextPageRequest())
        val loading = confirmed.copy(loading = true, listedPath = null, nextOffset = null, loadingPage = request)
        val paused = requireNotNull(FilesystemPaginationPolicy.pauseContinuation(loading, request, 11))
        check(paused.entries === rows && paused.nextPageRequest()?.offset == 500 && paused.listingRevision == 11L)
        check(paused.loadingPage == null && paused.listingCurrent)
        for (invalid in listOf(loading.copy(requestId = "other"), loading.copy(currentPath = "$root/other"),
            loading.copy(showHidden = false), loading.copy(listingRevision = 20), loading.copy(loadingPage = null),
            loading.copy(volumeVerificationPending = true), loading.copy(listingSnapshotId = null), loading.copy(error = "failed"))) {
            check(FilesystemPaginationPolicy.pauseContinuation(invalid, request, 11) == null)
        }
    }
    @Test fun projectionCancellationPropagatesFromFilteringAndSorting() {
        val root = "/storage/emulated/0"
        val rows = (1000 downTo 0).map { FilesystemBrowserEntry("$root/$it", "$it", FilesystemEntryKind.File) }
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "picker", entries = rows)
        for (stop in listOf(50, 1500)) {
            val sentinel = IllegalStateException("cancelled")
            var calls = 0
            val e = runCatching { StorageDirectoryViewPolicy.resolve(state, StorageViewOptions(sort = StorageSort.Name), checkActive = {
                if (++calls == stop) throw sentinel
            }) }.exceptionOrNull()
            check(e === sentinel)
        }
    }
}
