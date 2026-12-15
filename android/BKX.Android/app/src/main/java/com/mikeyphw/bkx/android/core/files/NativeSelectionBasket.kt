package com.mikeyphw.bkx.android.core.files

/** Picker-session identity only, not a filesystem inode or a durable permission. */
object NativeSelectionBasket {
    private val aliases = listOf("/sdcard", "/storage/self/primary", "/storage/emulated/0")
    fun identity(path: String): String {
        val alias = aliases.firstOrNull { path == it || path.startsWith("$it/") }
        return if (alias == null) path else "/storage/emulated/0" + path.removePrefix(alias)
    }

    fun <T> toggle(entries: List<T>, item: T, capacity: Int, path: (T) -> String): List<T> {
        val key = identity(path(item))
        if (entries.any { identity(path(it)) == key }) return entries.filterNot { identity(path(it)) == key }
        return if (entries.size < capacity.coerceAtLeast(0)) entries + item else entries
    }

    fun <T> remove(entries: List<T>, item: T, path: (T) -> String): List<T> =
        entries.filterNot { identity(path(it)) == identity(path(item)) }

    /** Treat shared-storage aliases as the same path; require a component boundary. */
    fun overlaps(first: String, second: String): Boolean {
        val a = identity(first).trimEnd('/').ifEmpty { "/" }
        val b = identity(second).trimEnd('/').ifEmpty { "/" }
        return a == b || a == "/" || b == "/" || a.startsWith("$b/") || b.startsWith("$a/")
    }

    fun <T> requireDisjoint(entries: List<T>, path: (T) -> String): List<T> {
        for (i in entries.indices) for (j in 0 until i) {
            require(!overlaps(path(entries[i]), path(entries[j]))) { "Choose either a folder or its contents, not both." }
        }
        return entries
    }

    /** Scope is the eligible rows in the current displayed result, not the whole filesystem.
     * Preserve off-screen selections and fail atomically if the resulting set exceeds capacity. */
    fun <T> bulk(entries: List<T>, visible: List<T>, capacity: Int, invert: Boolean, path: (T) -> String): List<T> {
        val uniqueVisible = visible.distinctBy { identity(path(it)) }
        val selected = entries.mapTo(hashSetOf()) { identity(path(it)) }
        val scope = uniqueVisible.mapTo(hashSetOf()) { identity(path(it)) }
        val retained = if (invert) entries.filterNot { identity(path(it)) in scope } else entries
        val next = retained + uniqueVisible.filterNot { identity(path(it)) in selected }
        require(next.size <= capacity.coerceAtLeast(0)) { "Not enough remaining source slots. Narrow the visible results or remove selections." }
        return requireDisjoint(next, path)
    }

    /** Folder size is not recursive data size; require the same kind and modification observation. */
    fun matchesEntryObservation(expectedPath: String, expectedSize: Long?, expectedModified: Long?, expectedDirectory: Boolean,
        actualPath: String, actualDirectory: Boolean, actualSize: Long?, actualModified: Long?): Boolean =
        if (expectedDirectory != actualDirectory) false
        else if (!expectedDirectory) matchesObservation(expectedPath, expectedSize, expectedModified,
            actualPath, true, actualSize, actualModified)
        else expectedPath == actualPath && actualModified != null && actualModified >= 0 &&
            (expectedModified == null || expectedModified == actualModified)

    fun matchesObservation(expectedPath: String, expectedSize: Long?, expectedModified: Long?,
        actualPath: String, actualIsFile: Boolean, actualSize: Long?, actualModified: Long?): Boolean =
        expectedPath == actualPath && actualIsFile && actualSize != null && actualSize >= 0 &&
            actualModified != null && actualModified >= 0 &&
            (expectedSize == null || expectedSize == actualSize) &&
            (expectedModified == null || expectedModified == actualModified)
}
