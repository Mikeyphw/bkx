package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import java.util.Locale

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
    val filtered: Boolean get() = query.isNotBlank() || filter != StorageKindFilter.All || advanced.active
    val customized: Boolean get() = listingOptions() != StorageViewOptions()
    /** Presentation changes never restart a directory scan or reorder results. */
    fun listingOptions(): StorageViewOptions = copy(layout = StorageLayout.List, thumbnails = false, metadata = true)
    val requiresCompleteListing: Boolean get() = filtered || sort != StorageSort.Listing || foldersFirst

    /** Canonical JSON string is echoed by the backend and bound to a snapshot key.
     * No display-only settings or paths may enter the projection. */
    fun backendProjection(): String? {
        if (!requiresCompleteListing) return ""
        val tokens = StorageAdvancedFilter.extensionTokens(advanced.extensions) ?: return null
        if (!advanced.valid || query.toByteArray(Charsets.UTF_8).size > 1024) return null
        fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                else -> if (c.code < 32) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
            }
            append('"')
        }
        val size = advanced.size.takeIf { it != StorageSizeFilter.Any }
        val age = advanced.age.takeIf { it != StorageAgeFilter.Any }
        val cutoff = age?.let { (advanced.anchorMillis - it.days * 86_400_000L).coerceAtLeast(0L) }
        return buildString {
            append("{\"query\":").append(quote(query.trim()))
            append(",\"kind\":").append(quote(filter.name))
            append(",\"sort\":").append(quote(sort.name))
            append(",\"descending\":").append(descending && sort != StorageSort.Listing)
            append(",\"folders_first\":").append(foldersFirst)
            append(",\"extensions\":").append(tokens.sorted().joinToString(",", "[", "]", transform = ::quote))
            append(",\"min_size\":").append(size?.minimum)
            append(",\"max_size_exclusive\":").append(size?.maximumExclusive)
            append(",\"min_modified\":").append(cutoff)
            append(",\"max_modified\":").append(advanced.anchorMillis.takeIf { age != null })
            append('}')
        }.takeIf { it.toByteArray(Charsets.UTF_8).size <= 4096 }
    }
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
        if (state.listingVersion != 2 && !state.legacyWindowed && options.requiresCompleteListing && !paused && StorageListingStatusPolicy.canShowEntries(state)) state.nextPageRequest() else null

    fun resolve(state: FilesystemBrowserUiState, options: StorageViewOptions, deferPartial: Boolean = false, checkActive: () -> Unit = {}): StorageDirectoryView {
        if (!StorageListingStatusPolicy.canShowEntries(state)) {
            return StorageDirectoryView(emptyList(), 0, false)
        }
        if (state.listingVersion == 2) {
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
        val query = options.query.trim()
        val advancedMatches = options.advanced.predicate()
        val matched = state.entries.filter { entry ->
            checkActive()
            advancedMatches(entry) && (query.isEmpty() || entry.name.contains(query, ignoreCase = true)) && when (options.filter) {
                StorageKindFilter.All -> true
                StorageKindFilter.Folders -> entry.kind == FilesystemEntryKind.Directory
                StorageKindFilter.Files -> entry.kind == FilesystemEntryKind.File
                StorageKindFilter.Other -> !entry.selectable
            }
        }
        val ordered = if (options.sort == StorageSort.Listing && !options.foldersFirst) matched else matched.sortedWith { a, b ->
            checkActive()
            val folders = if (options.foldersFirst) (a.kind != FilesystemEntryKind.Directory).compareTo(b.kind != FilesystemEntryKind.Directory) else 0
            if (folders != 0) folders else {
                val by = when (options.sort) {
                    StorageSort.Listing -> 0 // stable sort preserves the original sequence within each group
                    StorageSort.Name -> direction(a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT)), options.descending)
                    StorageSort.Modified -> compareKnown(a.modifiedAtEpochMillis?.takeIf { a.selectable && it >= 0 }, b.modifiedAtEpochMillis?.takeIf { b.selectable && it >= 0 }, options.descending)
                    StorageSort.Size -> compareKnown(a.sizeBytes?.takeIf { a.kind == FilesystemEntryKind.File && it >= 0 }, b.sizeBytes?.takeIf { b.kind == FilesystemEntryKind.File && it >= 0 }, options.descending)
                    StorageSort.Type -> direction(typeKey(a).compareTo(typeKey(b)), options.descending)
                }
                if (by != 0 || options.sort == StorageSort.Listing) by
                else compareValuesBy(a, b, { it.name.lowercase(Locale.ROOT) }, { it.name }, { it.path })
            }
        }
        checkActive()
        return localView(ordered)
    }

    private fun direction(value: Int, descending: Boolean): Int = if (descending) -value.sign() else value.sign()
    private fun Int.sign(): Int = compareTo(0)
    private fun compareKnown(a: Long?, b: Long?, descending: Boolean): Int = when {
        a == null && b == null -> 0
        a == null -> 1
        b == null -> -1
        else -> direction(a.compareTo(b), descending)
    }
    private fun typeKey(entry: FilesystemBrowserEntry): String = entry.kind.name + ":" +
        if (entry.kind == FilesystemEntryKind.File && '.' in entry.name) entry.name.substringAfterLast('.').lowercase(Locale.ROOT) else ""
}
