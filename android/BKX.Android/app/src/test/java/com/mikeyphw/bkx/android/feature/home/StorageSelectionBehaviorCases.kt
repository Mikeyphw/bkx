package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.backup.*
import com.mikeyphw.bkx.android.core.files.*

object StorageSelectionBehaviorCases {
    private const val root = "/storage/emulated/0/Download"
    private val a = FilesystemBrowserEntry("$root/a.txt", "a.txt", FilesystemEntryKind.File, 1)
    private val b = FilesystemBrowserEntry("$root/b.txt", "b.txt", FilesystemEntryKind.File, 2)
    private val folder = FilesystemBrowserEntry("$root/folder", "folder", FilesystemEntryKind.Directory)
    private val link = FilesystemBrowserEntry("$root/link", "link", FilesystemEntryKind.Symlink)
    private fun state() = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
        currentPath = root, listedPath = root, requestId = "request-one", entries = listOf(a, b, folder, link))
    private fun batch(vararg entries: FilesystemBrowserEntry) = NativeBackupBatch("request-one", root, true, entries.toList())
    private fun source(path: String) = BackupSourceSelection("path:$path", path.substringAfterLast('/'), path)
    fun atomicAdditionAndLimits() {
        val s = state(); val draft = BackupPlanDraft(source = source("$root/previous"))
        val next = NativeBackupBatchPolicy.apply(s, draft, batch(b, a))
        check(next.filesystemSources == listOf("$root/previous", b.path, a.path))
        check(draft.filesystemSources == listOf("$root/previous"))
        check(runCatching { NativeBackupBatchPolicy.apply(s, draft, batch(a, a)) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.apply(s, next, batch(a)) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.apply(s, draft, batch()) }.isFailure)
        val almost = BackupPlanDraft().addSources((1 until MAX_BACKUP_SOURCES).map { source("$root/previous-$it") })
        check(NativeBackupBatchPolicy.remaining(almost) == 1)
        check(runCatching { NativeBackupBatchPolicy.apply(s, almost, batch(a,b)) }.isFailure)
        check(NativeBackupBatchPolicy.apply(s, almost, batch(a)).sources.size == MAX_BACKUP_SOURCES)
    }
    fun staleAndUnsupportedSelections() {
        val s = state(); val draft = BackupPlanDraft()
        for (bad in listOf(s.copy(open = false), s.copy(requestId = "new"), s.copy(loading = true),
            s.copy(listedPath = "/different"), s.copy(error = "error"), s.copy(volumeVerificationPending = true),
            s.copy(showHidden = false), s.copy(entries = listOf(a.copy(sizeBytes = 9), b)),
            s.copy(entries = listOf(a, a, b)), s.copy(folderOnlyOverride = true))) {
            check(runCatching { NativeBackupBatchPolicy.apply(bad, draft, batch(a,b)) }.isFailure)
        }
        check(NativeBackupBatchPolicy.eligible(s, draft, folder))
        check(NativeBackupBatchPolicy.apply(s, draft, batch(a, folder)).filesystemSources == listOf(a.path, folder.path))
        for (bad in listOf(link, a.copy(path = "$root/sub/a.txt"))) {
            check(!NativeBackupBatchPolicy.eligible(s, draft, bad))
            check(runCatching { NativeBackupBatchPolicy.apply(s, draft, batch(a,bad)) }.isFailure)
        }
        for (path in listOf("/storage/ABCD-1234", "/mnt/media_rw/ABCD-1234", "/data/data/com.termux/files", "rclone://remote/root")) {
            check(!NativeBackupBatchPolicy.available(s.copy(currentPath = path, listedPath = path)))
        }
        for (target in FilesystemSelectionTarget.entries.filter { it != FilesystemSelectionTarget.BackupSource }) {
            check(!NativeBackupBatchPolicy.available(s.copy(target = target)))
        }
    }
    fun labelsAndSingleSelection() {
        for (target in FilesystemSelectionTarget.entries) {
            val s = state().copy(target = target)
            if (target.destination) {
                val repository = target in setOf(FilesystemSelectionTarget.RepositoryLocal, FilesystemSelectionTarget.RepositoryRemote, FilesystemSelectionTarget.RepositoryManagedDrive)
                check(StorageSelectionUiPolicy.title(target, s.folderOnly).contains(if (repository) "repository" else "destination"))
                check(StorageSelectionUiPolicy.folderAction(target) == if (repository) "Use repository folder" else "Use as destination")
                check(!s.canSelect(a.path, false))
            }
            if (!target.allowCurrentFolder) check(!s.canUseCurrentFolder)
        }
        check(StorageSelectionUiPolicy.title(FilesystemSelectionTarget.Archive, false) == "Choose archive")
        check(StorageSelectionUiPolicy.fileAction(FilesystemSelectionTarget.BackupSource) == "Add file")
        check(StorageSelectionUiPolicy.folderAction(FilesystemSelectionTarget.BackupSource) == "Add this folder")
        check(state().canUseCurrentFolder && state().canSelect(a.path, false))
    }
    fun sharedPickerEntryPoints() {
        val driveRoot = com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI
        for (target in FilesystemSelectionTarget.entries) {
            val boundary = driveRoot.takeIf { target == FilesystemSelectionTarget.RepositoryManagedDrive }
            val start = StoragePickerPolicy.initialBrowsePath(target, "", boundary)
            check(start.isEmpty() || StoragePickerPolicy.acceptsPath(target, start, boundary))
            check(StorageSelectionUiPolicy.title(target, target.folderOnly).isNotBlank())
            for (kind in PickerProviderKind.entries) {
                val expected = target == FilesystemSelectionTarget.BackupSource && kind == PickerProviderKind.Document
                check(StoragePickerPolicy.allowsMultipleProviderDocuments(target, kind) == expected)
                for (action in ExternalPickerAction.entries.filter { it.kind == kind }) check(ExternalPickerPolicy.multiple(target, action) == expected)
            }
            for (opaque in listOf("content://provider/tree/root", "bkx-volume://abcd-1234/folder", "/data/user/0/app/bkx/provider-staging/lease")) {
                check(StoragePickerPolicy.initialBrowsePath(target, opaque, boundary) == boundary.orEmpty())
            }
        }
        val remote = FilesystemSelectionTarget.SavedTransferSource
        val local = FilesystemSelectionTarget.SavedJobSource
        for ((value, expected) in listOf("rclone://remote" to "rclone://remote", "rclone://remote/" to "rclone://remote/",
            "rclone://remote/a%2Fb/file" to "rclone://remote/a%2Fb", "rclone://remote/file" to "rclone://remote")) {
            check(StoragePickerPolicy.savedSourceBrowseHint(remote, value) == expected)
        }
        for (value in listOf("/storage/emulated/0", "/sdcard", "/storage/ABCD-1234", "/mnt/media_rw/ABCD-1234", "content://provider/tree/root", "bkx-volume://abcd-1234/folder")) {
            check(StoragePickerPolicy.savedSourceBrowseHint(local, value) == value)
        }
        check(StoragePickerPolicy.savedSourceBrowseHint(local, "$root/a,b.txt\n/other") == root)
        check(StoragePickerPolicy.initialBrowsePath(FilesystemSelectionTarget.RepositoryManagedDrive, "rclone://other/path", driveRoot) == driveRoot)
        check(StoragePickerPolicy.initialBrowsePath(FilesystemSelectionTarget.RepositoryManagedDrive, driveRoot, null).isEmpty())
        check(StoragePickerPolicy.initialBrowsePath(FilesystemSelectionTarget.RepositoryRemote, root, null).isEmpty())
        check(StoragePickerPolicy.backupDestinationTarget(true) == FilesystemSelectionTarget.BackupArchiveDestination)
        check(StoragePickerPolicy.backupDestinationTarget(false) == FilesystemSelectionTarget.BackupDestination)
    }
    @JvmStatic fun main(args: Array<String>) {
        atomicAdditionAndLimits(); staleAndUnsupportedSelections(); labelsAndSingleSelection(); sharedPickerEntryPoints()
        println("STGUI09/STGUI13 selection: 4 groups PASS")
    }
}
