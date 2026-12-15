package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import org.junit.Test

class StorageAdvancedFilterTest {
    private val root = "/storage/emulated/0"
    private val now = 40L * 86_400_000
    private fun row(name: String, size: Long? = null, date: Long? = null, kind: FilesystemEntryKind = FilesystemEntryKind.File) =
        FilesystemBrowserEntry("$root/$name", name, kind, size, date)
    private fun state(rows: List<FilesystemBrowserEntry>) = FilesystemBrowserUiState(open = true,
        target = FilesystemSelectionTarget.BackupSource, requestId = "advanced", currentPath = root, listedPath = root, entries = rows)
    @Test fun literalExtensionsAndCompoundSuffixes() {
        val p = StorageAdvancedFilter(".JPG, tar.gz").predicate()
        check(p(row("photo.JPG")) && p(row("backup.tar.GZ")))
        check(!p(row("photo.jpg.tmp")) && !p(row(".jpg")) && !p(row("tar.gz")))
        check(!p(row("folder.jpg", kind = FilesystemEntryKind.Directory)))
        check(!p(row("link.jpg", kind = FilesystemEntryKind.Symlink)))
    }
    @Test fun invalidSyntaxFailsClosed() {
        for (bad in listOf("*.jpg", "a/b", "jpg,", "tar..gz", "[jpg]", "a\\b", "a".repeat(129), (1..17).joinToString(","))) {
            val filter = StorageAdvancedFilter(bad)
            check(!filter.valid && !filter.predicate()(row("a.jpg")))
        }
        check(StorageAdvancedFilter(" JPG, .jpg ").valid)
        check(StorageAdvancedFilter.extensionTokens(" JPG, .jpg ") == setOf("jpg"))
    }
    @Test fun sizeBoundariesExcludeUnknownAndNonFiles() {
        val mib = 1024L * 1024
        fun matches(filter: StorageSizeFilter, bytes: Long?) = StorageAdvancedFilter(size = filter).predicate()(row("a", bytes))
        check(matches(StorageSizeFilter.Empty, 0) && !matches(StorageSizeFilter.Empty, 1))
        check(matches(StorageSizeFilter.Small, mib - 1) && !matches(StorageSizeFilter.Small, mib))
        check(matches(StorageSizeFilter.Medium, mib) && !matches(StorageSizeFilter.Medium, 100 * mib))
        check(matches(StorageSizeFilter.Large, 100 * mib) && matches(StorageSizeFilter.Large, Long.MAX_VALUE))
        check(!matches(StorageSizeFilter.Small, null) && !matches(StorageSizeFilter.Small, -1))
        check(!StorageAdvancedFilter(size = StorageSizeFilter.Small).predicate()(row("dir", 0, kind = FilesystemEntryKind.Directory)))
    }
    @Test fun modificationWindowAnchoredAndBounded() {
        val p = StorageAdvancedFilter(age = StorageAgeFilter.Week, anchorMillis = now).predicate()
        val cutoff = now - 7 * 86_400_000L
        check(p(row("a", date = cutoff)) && p(row("a", date = now)))
        check(!p(row("a", date = cutoff - 1)) && !p(row("a", date = now + 1)))
        check(!p(row("a", date = null)) && !p(row("a", date = -1)))
        check(p(row("folder", date = now, kind = FilesystemEntryKind.Directory)))
        check(!p(row("link", date = now, kind = FilesystemEntryKind.Symlink)))
        check(!StorageAdvancedFilter(age = StorageAgeFilter.Day).valid)
    }
    @Test fun combinedCriteriaNeverAlterSourceOrEligibility() {
        val good = row("target.ZIP", 10, now)
        val rows = listOf(good, row("target.zip", 10, 0), row("target.txt", 10, now), row("other.zip", 10, now), row("target2.zip", null, now))
        val s = state(rows)
        val options = StorageViewOptions(query = "TARGET", filter = StorageKindFilter.Files,
            advanced = StorageAdvancedFilter("zip", StorageSizeFilter.Small, StorageAgeFilter.Day, now))
        check(StorageDirectoryViewPolicy.resolve(s, options).entries == listOf(good))
        check(s.entries == rows && s.canSelect(good.path, false))
        check(options.copy(layout = StorageLayout.Grid, thumbnails = true).listingOptions() == options)
        check(options.filtered && options.requiresCompleteListing)
    }
    @Test fun partialProjectionAndStaleListing() {
        val match = row("late.zip", 10)
        val initial = state((0 until 500).map { row("early-$it.txt", 2) }).copy(nextOffset = 500, listingTotal = 501, listingRevision = 1)
        val options = StorageViewOptions(advanced = StorageAdvancedFilter("zip"))
        check(StorageDirectoryViewPolicy.automaticPage(initial, options, false)?.offset == 500)
        check(StorageDirectoryViewPolicy.automaticPage(initial, options, true) == null)
        val partial = StorageDirectoryViewPolicy.resolve(initial, options)
        check(partial.more && partial.entries.isEmpty())
        check(StorageListingStatusPolicy.resolve(initial, partial, options).phase == StorageListingPhase.PartialEmpty)
        val complete = initial.copy(entries = initial.entries + match, nextOffset = null, listingRevision = 2)
        check(StorageDirectoryViewPolicy.resolve(complete, options).entries == listOf(match))
        check(StorageDirectoryViewPolicy.resolve(complete.copy(listedPath = "/wrong"), options).entries.isEmpty())
    }
}
