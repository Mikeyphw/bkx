package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.DirectoryText
import com.mikeyphw.bkx.android.core.files.DirectoryProjectionCriteria

internal enum class StorageSort(val label: String) {
    Listing("Original order"), Name("Name"), Modified("Modified date"), Size("Size"), Type("Type")
}
internal enum class StorageKindFilter(val label: String) {
    All("All entries"), Folders("Folders"), Files("Files"), Other("Other entries")
}
internal enum class StorageLayout(val label: String) { List("List"), Grid("Grid"), LargeGrid("Large grid") }
internal data class StorageViewOptions(
    val query: String = "",
    val sort: StorageSort = StorageSort.Listing,
    val descending: Boolean = false,
    val foldersFirst: Boolean = false,
    val filter: StorageKindFilter = StorageKindFilter.All,
    val layout: StorageLayout = StorageLayout.List,
    val thumbnails: Boolean = false,
    val metadata: Boolean = true,
    val advanced: StorageAdvancedFilter = StorageAdvancedFilter(),
) {
    val filtered: Boolean get() = DirectoryText.trim(query).isNotEmpty() || filter != StorageKindFilter.All || advanced.active
    val customized: Boolean get() = listingOptions() != StorageViewOptions()
    /** Presentation changes never restart a directory scan or reorder results. */
    fun listingOptions(): StorageViewOptions = copy(layout = StorageLayout.List, thumbnails = false, metadata = true)
    val requiresCompleteListing: Boolean get() = filtered || sort != StorageSort.Listing || foldersFirst

    fun criteria(): DirectoryProjectionCriteria? {
        if (!advanced.valid || !DirectoryText.valid(query) || query.toByteArray(Charsets.UTF_8).size > 1024) return null
        val tokens = StorageAdvancedFilter.extensionTokens(advanced.extensions) ?: return null
        val size = advanced.size.takeIf { it != StorageSizeFilter.Any }
        val age = advanced.age.takeIf { it != StorageAgeFilter.Any }
        return DirectoryProjectionCriteria(DirectoryText.trim(query), filter.name, sort.name, descending && sort != StorageSort.Listing,
            foldersFirst, tokens, size?.minimum, size?.maximumExclusive,
            age?.let { (advanced.anchorMillis - it.days * 86_400_000L).coerceAtLeast(0L) }, advanced.anchorMillis.takeIf { age != null })
    }

    /** Canonical JSON string is echoed by the backend and bound to a snapshot key.
     * No display-only settings or paths may enter the projection. */
    fun backendProjection(): String? = if (!requiresCompleteListing) "" else criteria()?.wire()

}
internal data class StorageDirectoryView(val entries: List<FilesystemBrowserEntry>, val loadedCount: Int, val more: Boolean, val indexed: Boolean = false, val windowStart: Int = 0, val windowEnd: Int = 0, val legacyWindowed: Boolean = false) {
    val summary: String get() = if (legacyWindowed) "${entries.size} displayed · legacy window $windowStart–$windowEnd of $loadedCount · Global search and ordering unavailable" else if (indexed) "${entries.size} displayed · indexed rows $windowStart–$windowEnd of $loadedCount" else if (more) "${entries.size} of $loadedCount loaded entries · More entries available (incomplete)"
        else "${entries.size} of $loadedCount entries · All pages loaded"
}

/** Presentation of already-admitted rows only. Never changes backend offset, path or selection authority. */
internal object StorageDirectoryViewPolicy {
    fun canToggleHidden(state: FilesystemBrowserUiState): Boolean = state.open && state.currentPath.isNotBlank() &&
        !state.volumeVerificationPending && !(state.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(state.currentPath))

    /** Only dispatch another page when the current view needs a complete directory and the
     * user has not paused loading. Stale/invalid/removable states never produce a request. */
    fun automaticPage(state: FilesystemBrowserUiState, options: StorageViewOptions, paused: Boolean) =
        if (!state.indexedListing && state.localProjectionCriteria == null && !state.legacyWindowed && options.requiresCompleteListing && !paused && StorageListingStatusPolicy.canShowEntries(state)) state.nextPageRequest() else null

    fun resolve(state: FilesystemBrowserUiState, options: StorageViewOptions, deferPartial: Boolean = false, checkActive: () -> Unit = {}): StorageDirectoryView {
        if (!StorageListingStatusPolicy.canShowEntries(state)) {
            return StorageDirectoryView(emptyList(), 0, false)
        }
        if (state.indexedListing) {
            // Global ordering and filtering already ran against the bounded disk index.
            // Never re-sort the local window or claim that its admitted count is the raw total.
            if (options.backendProjection() != state.listingProjection) return StorageDirectoryView(emptyList(), 0, false)
            val total = state.listingTotal ?: return StorageDirectoryView(emptyList(), 0, false)
            return StorageDirectoryView(state.entries, total, state.nextOffset != null, true, state.windowStart, state.nextOffset ?: total)
        }
        // Do not repeatedly sort/filter an expanding directory during automatic scanning.
        if (deferPartial && !state.legacyWindowed && state.nextOffset != null) return StorageDirectoryView(emptyList(), state.entries.size, true)
        fun localView(rows: List<FilesystemBrowserEntry>): StorageDirectoryView = if (state.legacyWindowed) {
            val total = state.listingTotal ?: 0
            StorageDirectoryView(rows, total, state.nextOffset != null, windowStart = state.windowStart,
                windowEnd = state.nextOffset ?: total, legacyWindowed = true)
        } else StorageDirectoryView(rows, state.entries.size, state.nextOffset != null)
        // The unfiltered original-order view needs no copy or sort of loaded entries.
        if (!options.filtered && options.sort == StorageSort.Listing && !options.foldersFirst) {
            return localView(state.entries)
        }
        checkActive()
        val criteria = options.criteria() ?: return localView(emptyList())
        val matched = state.entries.filter { entry -> checkActive(); criteria.matches(entry) }
        val ordered = if (options.sort == StorageSort.Listing && !options.foldersFirst) matched else matched.sortedWith { a, b ->
            checkActive(); criteria.compare(a, b)
        }
        checkActive()
        return localView(ordered)
    }

}
