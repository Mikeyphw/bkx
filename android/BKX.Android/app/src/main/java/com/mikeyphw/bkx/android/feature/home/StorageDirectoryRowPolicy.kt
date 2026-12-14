package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy

internal enum class StorageEntryGlyph { Folder, Archive, Image, Media, Document, File, Link, Unavailable }
internal enum class StorageEntryAction { Navigate, Choose, None }
internal data class StorageEntryPresentation(
    val glyph: StorageEntryGlyph,
    val kindLabel: String,
    val action: StorageEntryAction,
    val unavailable: String?,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
)

/** Presentation only. Never infer eligibility from an extension, metadata or display name. */
internal object StorageDirectoryRowPolicy {
    fun resolve(entry: FilesystemBrowserEntry, state: FilesystemBrowserUiState): StorageEntryPresentation {
        val kind = entry.kind
        val target = state.target
        val observedVolume = RemovableVolumePolicy.isObservedVolumePath(entry.path)
        val mount = if (observedVolume) RemovableVolumePolicy.observedSelection(entry.path, state.storageCatalog) else null
        val current = state.listingCurrent && !state.volumeVerificationPending &&
            state.entries.singleOrNull { it.path == entry.path } == entry
        val allowed = target != null && StoragePickerPolicy.acceptsPath(target, entry.path, state.boundary)
        val readableVolume = !observedVolume || (!state.catalogRefreshing && RemovableVolumePolicy.usable(mount, destination = false) &&
            (!RemovableVolumePolicy.isPrivilegedVolumePath(entry.path) ||
                (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity != null))
        val action = when {
            !current || !allowed || !readableVolume -> StorageEntryAction.None
            kind == FilesystemEntryKind.Directory -> StorageEntryAction.Navigate
            kind == FilesystemEntryKind.File && state.canSelect(entry.path, false) -> StorageEntryAction.Choose
            else -> StorageEntryAction.None
        }
        val reason = if (action != StorageEntryAction.None) null else when {
            !current -> "Listing not current"
            !allowed || !readableVolume -> "Location unavailable"
            kind == FilesystemEntryKind.Symlink -> "Links cannot be selected"
            kind == FilesystemEntryKind.Special -> "Special entry cannot be selected"
            kind == FilesystemEntryKind.Unreadable -> "Access unavailable"
            state.folderOnly -> "Choose a folder instead"
            else -> "Not selectable for this operation"
        }
        val glyph = when (kind) {
            FilesystemEntryKind.Directory -> StorageEntryGlyph.Folder
            FilesystemEntryKind.Symlink -> StorageEntryGlyph.Link
            FilesystemEntryKind.Special, FilesystemEntryKind.Unreadable -> StorageEntryGlyph.Unavailable
            FilesystemEntryKind.File -> fileGlyph(entry.name)
        }
        val label = when (kind) {
            FilesystemEntryKind.Directory -> "Folder"
            FilesystemEntryKind.File -> "File"
            FilesystemEntryKind.Symlink -> "Symbolic link"
            FilesystemEntryKind.Special -> "Special entry"
            FilesystemEntryKind.Unreadable -> "Unreadable entry"
        }
        val metadataCurrent = current && allowed && readableVolume
        return StorageEntryPresentation(glyph, label, action, reason,
            entry.sizeBytes?.takeIf { metadataCurrent && kind == FilesystemEntryKind.File && it >= 0 },
            entry.modifiedAtEpochMillis?.takeIf { metadataCurrent && entry.selectable && it >= 0 })
    }

    private fun fileGlyph(name: String): StorageEntryGlyph = when (name.substringAfterLast('.', "").lowercase()) {
        "zip", "tar", "gz", "zst", "xz", "bz2", "7z", "rar", "tgz", "apk" -> StorageEntryGlyph.Archive
        "jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "bmp", "svg" -> StorageEntryGlyph.Image
        "mp4", "mkv", "webm", "mov", "mp3", "flac", "ogg", "wav", "m4a", "aac" -> StorageEntryGlyph.Media
        "txt", "md", "pdf", "doc", "docx", "odt", "csv", "json", "xml", "log", "ini", "yaml", "yml" -> StorageEntryGlyph.Document
        else -> StorageEntryGlyph.File
    }
}
