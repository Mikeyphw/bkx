package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI

internal object StorageDirectoryRowBehaviorCases {
    private const val root = "/storage/emulated/0"
    private fun entry(name: String, kind: FilesystemEntryKind = FilesystemEntryKind.File, path: String = "$root/$name",
                      bytes: Long? = null, modified: Long? = null) = FilesystemBrowserEntry(path, name, kind, bytes, modified)
    private fun state(vararg entries: FilesystemBrowserEntry, target: FilesystemSelectionTarget = FilesystemSelectionTarget.BackupSource,
                      path: String = root) = FilesystemBrowserUiState(open = true, currentPath = path, listedPath = path,
        target = target, entries = entries.toList())
    private fun row(e: FilesystemBrowserEntry, s: FilesystemBrowserUiState) = StorageDirectoryRowPolicy.resolve(e, s)

    fun kindsAndSingleAction() {
        val folder = entry("backup.zip", FilesystemEntryKind.Directory)
        val archive = entry("backup.tar.ZST", bytes = 1024, modified = 0)
        val picture = entry("photo.HEIC")
        val media = entry("song.FLAC")
        val document = entry("very.long.filename.pdf")
        val unknown = entry("README")
        val link = entry("link.zip", FilesystemEntryKind.Symlink)
        val special = entry("special", FilesystemEntryKind.Special)
        val unreadable = entry("unreadable", FilesystemEntryKind.Unreadable)
        val s = state(folder, archive, picture, media, document, unknown, link, special, unreadable)
        val expected = listOf(StorageEntryGlyph.Folder, StorageEntryGlyph.Archive, StorageEntryGlyph.Image, StorageEntryGlyph.Media,
            StorageEntryGlyph.Document, StorageEntryGlyph.File, StorageEntryGlyph.Link, StorageEntryGlyph.Unavailable, StorageEntryGlyph.Unavailable)
        check(s.entries.map { row(it, s).glyph } == expected)
        check(row(folder, s).action == StorageEntryAction.Navigate)
        check(s.entries.drop(1).take(5).all { row(it, s).action == StorageEntryAction.Choose })
        check(s.entries.takeLast(3).all { row(it, s).action == StorageEntryAction.None && row(it, s).unavailable != null })
        check(row(archive, s).sizeBytes == 1024L && row(archive, s).modifiedAtEpochMillis == 0L)
        val destination = s.copy(target = FilesystemSelectionTarget.BackupDestination)
        check(row(folder, destination).action == StorageEntryAction.Navigate)
        check(row(archive, destination).action == StorageEntryAction.None)
        check(row(archive, destination).unavailable == "Choose a folder instead")
        check(row(folder, s.copy(target = FilesystemSelectionTarget.Archive)).action == StorageEntryAction.Navigate)
        check(row(archive, s.copy(folderOnlyOverride = true)).action == StorageEntryAction.None)
    }

    fun metadataAndFreshness() {
        val file = entry("a.zip", bytes = 0, modified = 1000)
        val folder = entry("folder", FilesystemEntryKind.Directory, bytes = 4096, modified = 1000)
        val absent = entry("absent")
        val invalid = entry("invalid", bytes = -1, modified = -1)
        val s = state(file, folder, invalid)
        check(row(file, s).sizeBytes == 0L)
        check(row(folder, s).sizeBytes == null && row(folder, s).modifiedAtEpochMillis == 1000L)
        check(row(invalid, s).sizeBytes == null && row(invalid, s).modifiedAtEpochMillis == null)
        check(row(absent, s).action == StorageEntryAction.None)
        for (stale in listOf(s.copy(open = false), s.copy(loading = true), s.copy(error = "Denied"),
            s.copy(listedPath = "$root/other"), s.copy(volumeVerificationPending = true),
            s.copy(entries = s.entries + file), s.copy(entries = s.entries.map { if (it == file) it.copy(sizeBytes = 1) else it }))) {
            val r = row(file, stale)
            check(r.action == StorageEntryAction.None && r.sizeBytes == null && r.modifiedAtEpochMillis == null)
        }
        check(row(file, s.copy(catalogRefreshing = true)).action == StorageEntryAction.Choose)
    }

    fun scopedAndRemovableRoutes() {
        val encoded = entry("a%20b", FilesystemEntryKind.Directory, "rclone://remote/a%20b")
        val scoped = state(encoded, target = FilesystemSelectionTarget.TransferSource, path = "rclone://remote/")
        check(row(encoded, scoped).action == StorageEntryAction.Navigate)
        val wrong = entry("outside", FilesystemEntryKind.Directory, "rclone://outside/folder")
        val managed = state(wrong, target = FilesystemSelectionTarget.RepositoryManagedDrive, path = BKX_GOOGLE_DRIVE_ROOT_URI)
            .copy(boundary = BKX_GOOGLE_DRIVE_ROOT_URI)
        check(row(wrong, managed).action == StorageEntryAction.None)
        val usb = "/storage/ABCD-1234"
        val file = entry("data.zip", path = "$usb/data.zip", bytes = 5)
        val folder = entry("docs", FilesystemEntryKind.Directory, "$usb/docs")
        val mount = StorageCatalogEntry("USB", StorageCapabilityReport(StorageEndpoint.RemovableVolume(usb, "abcd"), mapOf(
            StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "observed"),
            StorageCapability.Write to CapabilityAssessment(CapabilityState.Unavailable, "read only"))))
        val mounted = state(file, folder, path = usb).copy(storageCatalog = listOf(mount))
        check(row(file, mounted).action == StorageEntryAction.Choose)
        check(row(folder, mounted.copy(target = FilesystemSelectionTarget.BackupDestination)).action == StorageEntryAction.Navigate)
        for (stale in listOf(mounted.copy(catalogRefreshing = true), mounted.copy(storageCatalog = emptyList()), mounted.copy(volumeVerificationPending = true))) {
            check(row(file, stale).action == StorageEntryAction.None && row(file, stale).sizeBytes == null)
            check(row(folder, stale).action == StorageEntryAction.None)
        }
    }

    fun largeListingIndexAndAmbiguousPaths() {
        val backing = (0 until 6000).map { entry("file-$it") }
        var reads = 0
        val counted = object : AbstractList<FilesystemBrowserEntry>() {
            override val size: Int get() = backing.size
            override fun get(index: Int): FilesystemBrowserEntry { reads++; return backing[index] }
        }
        val s = state().copy(entries = counted)
        for (file in backing) check(s.uniqueEntry(file.path) == file)
        for (file in backing) check(s.canSelect(file.path, false))
        check(reads == backing.size) { "Repeated membership checks rescanned the listing: $reads" }
        val duplicate = backing[0]
        val ambiguous = s.copy(entries = backing + duplicate + duplicate.copy(sizeBytes = 5))
        check(ambiguous.uniqueEntry(duplicate.path) == null && !ambiguous.canSelect(duplicate.path, false))
        check(row(duplicate, ambiguous).action == StorageEntryAction.None)
        val changed = s.copy(entries = listOf(duplicate.copy(sizeBytes = 10)))
        check(changed.uniqueEntry(duplicate.path)?.sizeBytes == 10L)
        check(changed.uniqueEntry(backing[1].path) == null)
    }

    @JvmStatic fun main(args: Array<String>) {
        kindsAndSingleAction()
        metadataAndFreshness()
        scopedAndRemovableRoutes()
        largeListingIndexAndAmbiguousPaths()
        println("STGUI04/STGUI12 directory row behavior: PASS (4 groups)")
    }
}
