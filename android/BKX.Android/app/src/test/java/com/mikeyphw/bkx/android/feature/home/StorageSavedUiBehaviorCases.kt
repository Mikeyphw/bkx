package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

object StorageSavedUiBehaviorCases {
    private fun state(path: String = "/storage/emulated/0/Documents") = FilesystemBrowserUiState(
        open = true, target = FilesystemSelectionTarget.BackupSource, currentPath = path, listedPath = path, requestId = "one")
    private val empty = StorageLibrary()

    fun favoriteUsesDurableCurrentIdentity() {
        val s = state()
        val add = StorageSavedUiPolicy.favorite(s, empty, true, false)
        check(add.enabled && !add.pinned && add.ref?.identity == s.currentPath)
        val library = empty.pin(requireNotNull(add.ref))
        val remove = StorageSavedUiPolicy.favorite(s, library, true, false)
        check(remove.enabled && remove.pinned && remove.label.startsWith("Remove"))
        check(!StorageSavedUiPolicy.favorite(s, library, false, false).enabled)
        check(!StorageSavedUiPolicy.favorite(s, library, false, false).pinned)
        check(!StorageSavedUiPolicy.favorite(s, library, true, true).enabled)
        listOf(s.copy(open = false), s.copy(listedPath = "/other"), s.copy(loading = true),
            s.copy(catalogRefreshing = true), s.copy(volumeVerificationPending = true), s.copy(error = "failed"),
            state("/data/user/0/pkg/cache/bkx/provider-staging/lease"), state("/storage/ABCD-1234/folder")).forEach {
            val action = StorageSavedUiPolicy.favorite(it, library, true, false)
            check(!action.enabled && !action.pinned && action.ref == null)
        }
        val full = StorageLibrary(favorites = (0 until StorageLibrary.MAX_FAVORITES).map {
            StorageLocationRef(StorageLocationKind.Local, "/storage/emulated/0/folder$it")
        })
        check(!StorageSavedUiPolicy.favorite(s, full, true, false).enabled)
        check(StorageSavedUiPolicy.favorite(state(full.favorites.first().identity), full, true, false).enabled)
    }

    fun requestLocalBoundedScrollMemory() {
        val memory = StorageBrowseMemory(2)
        val a = requireNotNull(StorageSavedUiPolicy.browseKey(state("/storage/emulated/0/a")))
        val b = requireNotNull(StorageSavedUiPolicy.browseKey(state("/storage/emulated/0/b")))
        val c = requireNotNull(StorageSavedUiPolicy.browseKey(state("/storage/emulated/0/c")))
        val pos = StorageBrowsePosition(18, 25)
        memory.write(a, pos); memory.write(b, StorageBrowsePosition(4, 0))
        check(memory.read(a) == pos)
        memory.write(c, StorageBrowsePosition(0, 0))
        check(memory.read(b) == null && memory.read(a) == pos)
        check(StorageBrowseMemory().read(a) == null)
        val hidden = StorageSavedUiPolicy.browseKey(state(a.path).copy(showHidden = false))
        check(hidden != a && memory.read(requireNotNull(hidden)) == null)
        check(StorageSavedUiPolicy.browseKey(state("/storage/ABCD-1234/folder")) == null)
        check(StorageSavedUiPolicy.browseKey(state("/mnt/media_rw/ABCD-1234/folder")) == null)
        check(StorageSavedUiPolicy.browseKey(state().copy(open = false)) == null)
        check(StorageSavedUiPolicy.browseKey(state("rclone://remote/a%2Fb")) != StorageSavedUiPolicy.browseKey(state("rclone://remote/a/b")))
    }

    fun favoritesAndRecentRemainIndependent() {
        val a = requireNotNull(StorageSavedUiPolicy.currentRef(state()))
        val b = requireNotNull(StorageSavedUiPolicy.currentRef(state("/storage/emulated/0/Pictures")))
        val library = empty.pin(a).visit(a, 1).visit(b, 2).visit(a, 3)
        check(library.recent.map { it.ref } == listOf(a, b))
        check(library.clearRecent().favorites == listOf(a))
        check(library.unpin(a).recent == library.recent)
        check(library.forget(a).favorites == library.favorites)
        check(library.pin(b, a).favorites == listOf(b))
        check(StorageLocationPage.Saved.title == "Favorites" && StorageLocationPage.Recent.title == "Recent locations")
        val provider = StorageLocationRef(StorageLocationKind.ProviderTree, "content://provider/tree/opaque")
        check(StorageLibraryPolicy.resolve(provider, FilesystemSelectionTarget.BackupSource, emptyList(), null, false).status == LocationStatus.GrantMissing)
    }
    @JvmStatic fun main(args: Array<String>) {
        favoriteUsesDurableCurrentIdentity(); requestLocalBoundedScrollMemory(); favoritesAndRecentRemainIndependent()
        println("STGUI07 saved locations: 3 groups PASS")
    }
}
