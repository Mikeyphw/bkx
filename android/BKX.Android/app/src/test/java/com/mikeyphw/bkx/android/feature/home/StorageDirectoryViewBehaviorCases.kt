package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

object StorageDirectoryViewBehaviorCases {
    private const val root = "/storage/emulated/0"
    private fun entry(name: String, kind: FilesystemEntryKind = FilesystemEntryKind.File, size: Long? = null, date: Long? = null) =
        FilesystemBrowserEntry("$root/$name", name, kind, size, date)
    private val rows = listOf(entry("z.ZIP", size = 9, date = 90), entry("B", FilesystemEntryKind.Directory, date = 10),
        entry("a.zip", size = 2, date = 20), entry("A.txt", date = -1), entry("[a].txt", size = -1),
        entry("link", FilesystemEntryKind.Symlink, size = 100, date = 200), entry(".hidden", size = 0, date = 0))
    private fun state() = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
        currentPath = root, listedPath = root, requestId = "one", entries = rows, nextOffset = 500)
    private fun names(options: StorageViewOptions) = StorageDirectoryViewPolicy.resolve(state(), options).entries.map { it.name }
    fun literalSearchAndPagination() {
        val s = state()
        check(StorageDirectoryViewPolicy.resolve(s, StorageViewOptions()).entries === s.entries)
        check(StorageDirectoryViewPolicy.resolve(s, StorageViewOptions(query = "  ")).entries === s.entries)
        check(names(StorageViewOptions(query = "ZIP")) == listOf("z.ZIP", "a.zip"))
        check(names(StorageViewOptions(query = "[a]")) == listOf("[a].txt"))
        check(names(StorageViewOptions(query = ".hidden")) == listOf(".hidden"))
        val empty = StorageDirectoryViewPolicy.resolve(s, StorageViewOptions(query = "absent"))
        check(empty.entries.isEmpty() && empty.more && empty.loadedCount == rows.size && empty.summary.contains("More entries available"))
        check(!StorageDirectoryViewPolicy.resolve(s.copy(nextOffset = null), StorageViewOptions(query = "absent")).more)
        val next = entry("absent.txt")
        check(StorageDirectoryViewPolicy.resolve(s.copy(entries = rows + next), StorageViewOptions(query = "absent")).entries == listOf(next))
        check(s.entries == rows && s.nextOffset == 500)
    }
    fun orderingAndFilters() {
        check(names(StorageViewOptions(sort = StorageSort.Size)).take(3) == listOf(".hidden", "a.zip", "z.ZIP"))
        check(names(StorageViewOptions(sort = StorageSort.Size, descending = true)).take(3) == listOf("z.ZIP", "a.zip", ".hidden"))
        check(names(StorageViewOptions(sort = StorageSort.Modified, descending = true)).take(4) == listOf("z.ZIP", "a.zip", "B", ".hidden"))
        check(names(StorageViewOptions(sort = StorageSort.Name, descending = true, foldersFirst = true)).first() == "B")
        check(names(StorageViewOptions(foldersFirst = true)) == listOf("B") + rows.filter { it.name != "B" }.map { it.name })
        check(names(StorageViewOptions(filter = StorageKindFilter.Folders)) == listOf("B"))
        check(names(StorageViewOptions(filter = StorageKindFilter.Other)) == listOf("link"))
        check(names(StorageViewOptions(filter = StorageKindFilter.Files)).size == 5)
        check(names(StorageViewOptions(sort = StorageSort.Type)).toSet() == rows.map { it.name }.toSet())
        check(names(StorageViewOptions(sort = StorageSort.Name)) == listOf(".hidden", "[a].txt", "A.txt", "a.zip", "B", "link", "z.ZIP"))
    }
    fun staleStateAndScrollIsolation() {
        val s = state()
        for (bad in listOf(s.copy(open = false), s.copy(loading = true), s.copy(listedPath = "/other"), s.copy(error = "failed"),
            s.copy(volumeVerificationPending = true), s.copy(currentPath = "/storage/ABCD-1234", listedPath = "/storage/ABCD-1234", catalogRefreshing = true))) {
            val view = StorageDirectoryViewPolicy.resolve(bad, StorageViewOptions())
            check(view.entries.isEmpty() && !view.more)
        }
        check(StorageDirectoryViewPolicy.canToggleHidden(s))
        check(!StorageDirectoryViewPolicy.canToggleHidden(s.copy(open = false)))
        check(!StorageDirectoryViewPolicy.canToggleHidden(s.copy(volumeVerificationPending = true)))
        val a = requireNotNull(StorageSavedUiPolicy.browseKey(s))
        val b = requireNotNull(StorageSavedUiPolicy.browseKey(s, StorageViewOptions(query = "zip")))
        val c = requireNotNull(StorageSavedUiPolicy.browseKey(s, StorageViewOptions(sort = StorageSort.Name)))
        val memory = StorageBrowseMemory(); memory.write(a, StorageBrowsePosition(4, 12))
        check(memory.read(b) == null && memory.read(c) == null && memory.read(a) == StorageBrowsePosition(4, 12))
        check(StorageSavedUiPolicy.browseKey(s.copy(showHidden = false)) != a)
        check(!s.canSelect(rows.first { it.name == "link" }.path, false))
    }
    fun completeDirectoryAcrossPages() {
        val query = StorageViewOptions(query = "needle", sort = StorageSort.Size)
        val first = (0 until 500).map { entry("part-$it", size = it.toLong()) }
        val second = (500 until 1000).map { entry("part-$it", size = it.toLong()) }
        val third = listOf(entry("needle-large", size = 9999), entry("needle-small", size = 1))
        val initial = state().copy(entries = first, nextOffset = 500, listingTotal = 1002, listingRevision = 1)
        val firstRequest = requireNotNull(StorageDirectoryViewPolicy.automaticPage(initial, query, false))
        check(firstRequest.offset == 500 && firstRequest.revision == 1L)
        check(StorageDirectoryViewPolicy.automaticPage(initial, StorageViewOptions(), false) == null)
        check(StorageDirectoryViewPolicy.automaticPage(initial, query, true) == null)
        val hiddenPartial = StorageDirectoryViewPolicy.resolve(initial, query, deferPartial = true)
        check(hiddenPartial.entries.isEmpty() && hiddenPartial.more && hiddenPartial.loadedCount == 500)
        val pausedPartial = StorageDirectoryViewPolicy.resolve(initial, query)
        check(pausedPartial.more && pausedPartial.summary.contains("incomplete"))
        val afterSecond = initial.copy(entries = requireNotNull(FilesystemPaginationPolicy.merge(first, second)), nextOffset = 1000, listingRevision = 2)
        check(StorageDirectoryViewPolicy.automaticPage(afterSecond, query, false)?.offset == 1000)
        val completed = afterSecond.copy(entries = requireNotNull(FilesystemPaginationPolicy.merge(afterSecond.entries, third)), nextOffset = null, listingRevision = 3)
        val finalView = StorageDirectoryViewPolicy.resolve(completed, query, deferPartial = true)
        check(finalView.entries == listOf(third[1], third[0]) && !finalView.more && finalView.loadedCount == 1002)
        check(finalView.summary.contains("All pages loaded"))
        check(StorageDirectoryViewPolicy.automaticPage(completed, query, false) == null)
        val bySize = StorageDirectoryViewPolicy.resolve(completed, StorageViewOptions(sort = StorageSort.Size, descending = true)).entries
        check(bySize.first() == third[0] && bySize.size == 1002 && bySize.zipWithNext().all { (a, b) -> a.sizeBytes!! >= b.sizeBytes!! })
        check(StorageDirectoryViewPolicy.automaticPage(initial, StorageViewOptions(foldersFirst = true), false) != null)
        check(StorageDirectoryViewPolicy.automaticPage(initial, StorageViewOptions(filter = StorageKindFilter.Files), false) != null)
        check(StorageDirectoryViewPolicy.automaticPage(initial, StorageViewOptions(sort = StorageSort.Name), false) != null)
        for (changed in listOf(initial.copy(listingRevision = 2), initial.copy(requestId = "two"), initial.copy(showHidden = false),
            initial.copy(currentPath = "$root/next", listedPath = "$root/next"))) {
            check(changed.nextPageRequest() != firstRequest)
        }
        for (stale in listOf(initial.copy(loading = true), initial.copy(error = "denied"), initial.copy(listedPath = null),
            initial.copy(open = false), initial.copy(volumeVerificationPending = true), initial.copy(listingTotal = 500),
            initial.copy(currentPath = "/storage/ABCD-1234", listedPath = "/storage/ABCD-1234", catalogRefreshing = true))) {
            check(StorageDirectoryViewPolicy.automaticPage(stale, query, false) == null)
        }
    }
    fun strictPaginationAndDuplicateRefusal() {
        fun page(offset: Int, count: Int, total: Int, more: Boolean, previous: Int? = null, remote: Boolean = false) =
            FilesystemPaginationPolicy.page(offset, count,
                "Listed $count of $total " + (if (remote) "remote entries." else "entries in $root.") + (if (more) " More entries are available." else ""), previous)
        check(page(0, 500, 1002, true)?.nextOffset == 500)
        check(page(500, 500, 1002, true, 1002, true)?.nextOffset == 1000)
        check(page(1000, 2, 1002, false, 1002)?.nextOffset == null)
        check(page(0, 0, 0, false) == FilesystemPaginationPolicy.Page(0, null))
        check(page(0, 500, 500, false) == FilesystemPaginationPolicy.Page(500, null))
        check(page(500, 500, 1000, false, 1002) == null)
        check(page(500, 1, 1000, true, 1000) == null)
        check(page(500, 0, 500, false, 500) == null)
        check(page(500, 500, 1000, false, null) == null)
        check(page(0, 500, 1000, false) == null)
        check(page(1, 499, 500, false, 500) == null)
        check(FilesystemPaginationPolicy.page(0, 499, "Listed 500 of 500 remote entries.", null) == null)
        check(FilesystemPaginationPolicy.page(0, 0, "unknown result", null) == null)
        check(FilesystemPaginationPolicy.page(0, 0, "Listed 0 of 2147483648 remote entries.", null) == null)
        check(FilesystemPaginationPolicy.merge(rows, listOf(rows.first())) == null)
        check(FilesystemPaginationPolicy.merge(emptyList(), listOf(rows.first(), rows.first())) == null)
        var calls = 0
        check(FilesystemPaginationPolicy.merge(rows, listOf(entry("next"))) { calls++ }?.size == rows.size + 1)
        check(calls == rows.size + 1)
    }
    @JvmStatic fun main(args: Array<String>) {
        literalSearchAndPagination(); orderingAndFilters(); staleStateAndScrollIsolation()
        completeDirectoryAcrossPages(); strictPaginationAndDuplicateRefusal()
        println("STGUI08/STGUI13A directory view: 5 groups PASS")
    }
}
