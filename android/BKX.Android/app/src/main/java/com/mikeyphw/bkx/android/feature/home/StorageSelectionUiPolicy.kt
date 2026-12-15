package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget

/** Shared operation-specific copy; eligibility remains owned by the core picker policy. */
internal object StorageSelectionUiPolicy {
    fun title(target: FilesystemSelectionTarget, folderOnly: Boolean): String = when (target) {
        FilesystemSelectionTarget.BackupSource -> "Choose backup source"
        FilesystemSelectionTarget.BackupDestination -> "Choose backup destination"
        FilesystemSelectionTarget.BackupArchiveDestination -> "Choose archive destination"
        FilesystemSelectionTarget.Archive -> "Choose archive"
        FilesystemSelectionTarget.ChrootImportArchive -> "Choose chroot archive"
        FilesystemSelectionTarget.RestoreDestination, FilesystemSelectionTarget.SnapshotRestoreDestination -> "Choose restore destination"
        FilesystemSelectionTarget.TransferSource, FilesystemSelectionTarget.TransferPushSource -> if (folderOnly) "Choose transfer source folder" else "Choose transfer source"
        FilesystemSelectionTarget.TransferDestination, FilesystemSelectionTarget.TransferPullDestination -> "Choose transfer destination"
        FilesystemSelectionTarget.RepositoryLocal, FilesystemSelectionTarget.RepositoryRemote, FilesystemSelectionTarget.RepositoryManagedDrive -> "Choose repository folder"
        FilesystemSelectionTarget.SavedJobSource, FilesystemSelectionTarget.SavedArchiveSource -> "Choose saved job source"
        FilesystemSelectionTarget.SavedTransferSource -> "Choose saved transfer source"
        FilesystemSelectionTarget.SavedTransferSyncSource -> "Choose saved sync source folder"
        FilesystemSelectionTarget.SavedArchiveDestination -> "Choose saved archive destination"
        FilesystemSelectionTarget.SavedJobDestination, FilesystemSelectionTarget.SavedLocalDestination -> "Choose saved job destination"
    }
    fun folderAction(target: FilesystemSelectionTarget): String = when (target) {
        FilesystemSelectionTarget.RepositoryLocal, FilesystemSelectionTarget.RepositoryRemote, FilesystemSelectionTarget.RepositoryManagedDrive -> "Use repository folder"
        FilesystemSelectionTarget.BackupSource -> "Add this folder"
        else -> if (target.destination) "Use as destination" else "Use this folder"
    }
    fun fileAction(target: FilesystemSelectionTarget?): String = when (target) {
        FilesystemSelectionTarget.BackupSource -> "Add file"
        FilesystemSelectionTarget.Archive, FilesystemSelectionTarget.ChrootImportArchive -> "Choose archive"
        else -> "Choose file"
    }
}
