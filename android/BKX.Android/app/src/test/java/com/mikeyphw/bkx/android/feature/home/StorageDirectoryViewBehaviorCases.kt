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
        check(StorageDirectoryViewPolicy.resolve(s, StorageViewOptions()).entries == rows)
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
    @JvmStatic fun main(args: Array<String>) {
        literalSearchAndPagination(); orderingAndFilters(); staleStateAndScrollIsolation()
        println("STGUI08 directory view: 3 groups PASS")
    }
}
