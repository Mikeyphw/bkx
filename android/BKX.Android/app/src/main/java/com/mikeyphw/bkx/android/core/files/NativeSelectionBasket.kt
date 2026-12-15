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

    fun matchesObservation(expectedPath: String, expectedSize: Long?, expectedModified: Long?,
        actualPath: String, actualIsFile: Boolean, actualSize: Long?, actualModified: Long?): Boolean =
        expectedPath == actualPath && actualIsFile && actualSize != null && actualSize >= 0 &&
            actualModified != null && actualModified >= 0 &&
            (expectedSize == null || expectedSize == actualSize) &&
            (expectedModified == null || expectedModified == actualModified)
}
