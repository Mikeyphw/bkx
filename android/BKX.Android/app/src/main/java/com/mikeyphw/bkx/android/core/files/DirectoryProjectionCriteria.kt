package com.mikeyphw.bkx.android.core.files

/** The same literal, scalar-based filter and comparator as the v2 engine. */
data class DirectoryProjectionCriteria(
    val query: String, val kind: String, val sort: String, val descending: Boolean, val foldersFirst: Boolean,
    val extensions: Set<String>, val minSize: Long?, val maxSize: Long?, val minModified: Long?, val maxModified: Long?,
) {
    fun wire(): String? {
        if (!DirectoryText.valid(query) || query.toByteArray(Charsets.UTF_8).size > 1024 ||
            kind !in setOf("All", "Folders", "Files", "Other") || sort !in setOf("Listing", "Name", "Modified", "Size", "Type") ||
            extensions.size > 16 || extensions.any { !DirectoryText.valid(it) || it.codePointCount(0, it.length) !in 1..32 ||
                it.split('.').any { part -> part.isEmpty() || !DirectoryText.alnum(part) } } ||
            listOfNotNull(minSize, maxSize, minModified, maxModified).any { it < 0 } ||
            (minSize != null && maxSize != null && minSize >= maxSize) ||
            (minModified != null && maxModified != null && minModified > maxModified)) return null
        fun quote(value: String): String = buildString {
            append('"'); for (c in value) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                else -> if (c.code < 32) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
            }; append('"')
        }
        return buildString {
            append("{\"query\":").append(quote(DirectoryText.trim(query)))
            append(",\"kind\":").append(quote(kind)).append(",\"sort\":").append(quote(sort))
            append(",\"descending\":").append(descending && sort != "Listing")
            append(",\"folders_first\":").append(foldersFirst)
            append(",\"extensions\":").append(extensions.sorted().joinToString(",", "[", "]", transform = ::quote))
            append(",\"min_size\":").append(minSize).append(",\"max_size_exclusive\":").append(maxSize)
            append(",\"min_modified\":").append(minModified).append(",\"max_modified\":").append(maxModified).append('}')
        }.takeIf { it.toByteArray(Charsets.UTF_8).size <= 4096 }
    }
    private val foldedQuery = DirectoryText.fold(DirectoryText.trim(query))
    private val suffixes = extensions.map { "." + DirectoryText.fold(it) }
    fun matches(row: FilesystemBrowserEntry): Boolean {
        if (!DirectoryText.valid(row.name) || !DirectoryText.valid(row.path)) return false
        val name = DirectoryText.fold(row.name)
        if (!name.contains(foldedQuery)) return false
        if (when (kind) {
            "All" -> false; "Folders" -> row.kind != FilesystemEntryKind.Directory
            "Files" -> row.kind != FilesystemEntryKind.File; "Other" -> row.selectable; else -> true
        }) return false
        if (suffixes.isNotEmpty() && (row.kind != FilesystemEntryKind.File || suffixes.none { name.length > it.length && name.endsWith(it) })) return false
        if (minSize != null || maxSize != null) {
            val size = row.sizeBytes ?: return false
            if (row.kind != FilesystemEntryKind.File || size < 0 || minSize?.let { size < it } == true || maxSize?.let { size >= it } == true) return false
        }
        if (minModified != null || maxModified != null) {
            val time = row.modifiedAtEpochMillis ?: return false
            if (!row.selectable || time < 0 || minModified?.let { time < it } == true || maxModified?.let { time > it } == true) return false
        }
        return true
    }
    private fun known(a: Long?, b: Long?): Int = when {
        a == null && b == null -> 0; a == null -> 1; b == null -> -1
        else -> direction(a.compareTo(b))
    }
    private fun direction(n: Int): Int = if (descending) -n.compareTo(0) else n.compareTo(0)
    private fun type(row: FilesystemBrowserEntry): String = row.kind.name + ":" +
        if (row.kind == FilesystemEntryKind.File && '.' in row.name) DirectoryText.fold(row.name.substringAfterLast('.')) else ""
    fun compare(a: FilesystemBrowserEntry, b: FilesystemBrowserEntry): Int {
        if (foldersFirst) {
            val n = (a.kind != FilesystemEntryKind.Directory).compareTo(b.kind != FilesystemEntryKind.Directory)
            if (n != 0) return n
        }
        if (sort == "Listing") return 0 // stable original order within each group
        val n = when (sort) {
            "Name" -> direction(DirectoryText.compare(DirectoryText.fold(a.name), DirectoryText.fold(b.name)))
            "Type" -> direction(DirectoryText.compare(type(a), type(b)))
            "Size" -> known(a.sizeBytes?.takeIf { a.kind == FilesystemEntryKind.File && it >= 0 }, b.sizeBytes?.takeIf { b.kind == FilesystemEntryKind.File && it >= 0 })
            "Modified" -> known(a.modifiedAtEpochMillis?.takeIf { a.selectable && it >= 0 }, b.modifiedAtEpochMillis?.takeIf { b.selectable && it >= 0 })
            else -> error("Invalid directory order")
        }
        if (n != 0) return n
        return DirectoryText.compare(DirectoryText.fold(a.name), DirectoryText.fold(b.name)).takeIf { it != 0 }
            ?: DirectoryText.compare(a.name, b.name).takeIf { it != 0 } ?: DirectoryText.compare(a.path, b.path)
    }
}
