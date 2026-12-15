package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.DirectoryText

internal enum class StorageSizeFilter(val label: String, val minimum: Long = 0, val maximumExclusive: Long? = null) {
    Any("Any size"), Empty("Empty files", maximumExclusive = 1), Small("Below 1 MiB", 0, 1024L * 1024),
    Medium("1–100 MiB", 1024L * 1024, 100L * 1024 * 1024), Large("100 MiB or more", 100L * 1024 * 1024)
}
internal enum class StorageAgeFilter(val label: String, val days: Int = 0) {
    Any("Any modification date"), Day("Past 24 hours", 1), Week("Past 7 days", 7), Month("Past 30 days", 30)
}

/** Folder-local display criteria. No new reads, permission requests or selection authority. */
internal data class StorageAdvancedFilter(
    val extensions: String = "",
    val size: StorageSizeFilter = StorageSizeFilter.Any,
    val age: StorageAgeFilter = StorageAgeFilter.Any,
    val anchorMillis: Long = 0,
) {
    val active: Boolean get() = DirectoryText.trim(extensions).isNotEmpty() || size != StorageSizeFilter.Any || age != StorageAgeFilter.Any
    val valid: Boolean get() = extensions.length <= 128 && extensionTokens(extensions) != null &&
        (age == StorageAgeFilter.Any || anchorMillis > 0)

    fun summary(): List<String> = buildList {
        if (DirectoryText.trim(extensions).isNotEmpty()) add("Extensions: $extensions")
        if (this@StorageAdvancedFilter.size != StorageSizeFilter.Any) add(this@StorageAdvancedFilter.size.label)
        if (age != StorageAgeFilter.Any) add(age.label)
    }

    /** Compile once per projection. Invalid criteria fail closed, never widen results. */
    fun predicate(): (FilesystemBrowserEntry) -> Boolean {
        val tokens = extensionTokens(extensions)
        if (!valid || tokens == null) return { false }
        val cutoff = if (age == StorageAgeFilter.Any) 0L else (anchorMillis - age.days * 86_400_000L).coerceAtLeast(0L)
        return { entry ->
            val extensionMatch = tokens.isEmpty() || (entry.kind == FilesystemEntryKind.File &&
                DirectoryText.fold(entry.name).let { name -> tokens.any { name.length > it.length + 1 && name.endsWith(".$it") } })
            val sizeMatch = size == StorageSizeFilter.Any || (entry.kind == FilesystemEntryKind.File &&
                entry.sizeBytes?.let { it >= size.minimum && (size.maximumExclusive == null || it < size.maximumExclusive) } == true)
            val ageMatch = age == StorageAgeFilter.Any || (entry.selectable &&
                entry.modifiedAtEpochMillis?.let { it in cutoff..anchorMillis } == true)
            extensionMatch && sizeMatch && ageMatch
        }
    }

    companion object {
        /** Literal suffixes, including compound extensions. No regex/globs or path fragments. */
        fun extensionTokens(input: String): Set<String>? {
            if (input.length > 128) return null
            if (!DirectoryText.valid(input)) return null
            if (DirectoryText.trim(input).isEmpty()) return emptySet()
            val tokens = input.split(',').map { DirectoryText.fold(DirectoryText.trim(it).removePrefix(".")) }
            if (tokens.size > 16 || tokens.any { token -> token.codePointCount(0, token.length) !in 1..32 ||
                    token.split('.').any { part -> part.isEmpty() || !DirectoryText.alnum(part) } }) return null
            return tokens.toSet()
        }
    }
}
