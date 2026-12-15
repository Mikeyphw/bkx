package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageLibrary
import com.mikeyphw.bkx.android.core.files.StorageLibraryPolicy
import com.mikeyphw.bkx.android.core.files.StorageLocationRef

internal data class StorageFavoriteAction(val ref: StorageLocationRef?, val pinned: Boolean, val enabled: Boolean) {
    val label: String get() = when {
        pinned -> "Remove current folder from favorites"
        else -> "Add current folder to favorites"
    }
}

internal data class StorageBrowsePosition(val index: Int, val offset: Int) {
    init { require(index >= 0 && offset >= 0) }
}
internal data class StorageBrowseKey(val path: String, val showHidden: Boolean, val viewOptions: StorageViewOptions = StorageViewOptions(), val windowStart: Int = 0)

/** Request-owned presentation memory; never a saved location, permission or navigation authority. */
internal class StorageBrowseMemory(private val limit: Int = 12) {
    init { require(limit > 0) }
    private val positions = LinkedHashMap<StorageBrowseKey, StorageBrowsePosition>()
    fun read(key: StorageBrowseKey): StorageBrowsePosition? = positions.remove(key)?.also { positions[key] = it }
    fun write(key: StorageBrowseKey, position: StorageBrowsePosition) {
        positions.remove(key)
        positions[key] = position
        while (positions.size > limit) positions.remove(positions.keys.first())
    }
}

internal object StorageSavedUiPolicy {
    fun currentRef(state: FilesystemBrowserUiState): StorageLocationRef? =
        if (state.listingCurrent && !state.catalogRefreshing && !state.volumeVerificationPending)
            StorageLibraryPolicy.folder(state.currentPath, state.storageLibraryCatalog) else null

    fun favorite(state: FilesystemBrowserUiState, library: StorageLibrary, ready: Boolean, repairing: Boolean): StorageFavoriteAction {
        val ref = currentRef(state)
        val pinned = ready && ref != null && ref in library.favorites
        return StorageFavoriteAction(ref, pinned, ready && !repairing && ref != null && (pinned || library.favorites.size < StorageLibrary.MAX_FAVORITES))
    }

    // A reused mount path may denote a different device. Do not restore its previous scroll.
    // Hidden-file filtering also changes row positions; keep separate exact-path keys.
    fun browseKey(state: FilesystemBrowserUiState, viewOptions: StorageViewOptions = StorageViewOptions()): StorageBrowseKey? = state.currentPath.takeIf {
        state.open && it.isNotBlank() && !RemovableVolumePolicy.isObservedVolumePath(it)
    }?.let { StorageBrowseKey(it, state.showHidden, viewOptions, state.windowStart) }
}
