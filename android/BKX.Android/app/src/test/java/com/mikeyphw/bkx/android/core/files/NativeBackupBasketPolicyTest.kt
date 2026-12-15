package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import org.junit.Test

class NativeBackupBasketPolicyTest {
    private val folder = "/storage/emulated/0/Download"
    private val a = FilesystemBrowserEntry("$folder/a", "a", FilesystemEntryKind.File, 5, 10)
    private val b = FilesystemBrowserEntry("/storage/emulated/0/Documents/b", "b", FilesystemEntryKind.File, 7, 11)
    private val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
        requestId = "basket", currentPath = folder, listedPath = folder, entries = listOf(a))
    private val batch = NativeBackupBatch("basket", folder, true, listOf(a,b))
    @Test fun verifiesBothDirectoriesBeforeAtomicCommit() {
        val draft = BackupPlanDraft()
        check(NativeBackupBatchPolicy.prepareBasket(state, draft, batch) == listOf(a,b))
        val next = NativeBackupBatchPolicy.applyVerifiedBasket(state, draft, batch, listOf(a,b))
        check(next.filesystemSources == listOf(a.path,b.path)); check(draft.filesystemSources.isEmpty())
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(state, draft, batch, listOf(a)) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(state, draft, batch, listOf(a,b.copy(sizeBytes = 9))) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(state, draft, batch, listOf(b,a)) }.isFailure)
    }
    @Test fun rejectsStaleAndUnsupportedSources() {
        val draft = BackupPlanDraft()
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(state.copy(requestId = "other"), draft, batch) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(state.copy(basketVerificationPending = true), draft, batch) }.isFailure)
        val alias = a.copy(path = "/sdcard/Download/a")
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(state, draft, batch.copy(entries = listOf(a,alias))) }.isFailure)
        for (path in listOf("/storage/ABCD-1234/a", "/mnt/media_rw/ABCD-1234/a", "/data/data/secret/a", "rclone://remote/a", "$folder/../a")) {
            check(runCatching { NativeBackupBatchPolicy.prepareBasket(state, draft, batch.copy(entries = listOf(a.copy(path = path)))) }.isFailure)
        }
    }
    @Test fun verifiesFolderAndFileAndRejectsOverlaps() {
        val dir = FilesystemBrowserEntry("$folder/photos", "photos", FilesystemEntryKind.Directory, 4096, 10)
        val child = a.copy(path = "${dir.path}/child")
        val listing = state.copy(entries = listOf(a, dir))
        val draft = BackupPlanDraft()
        check(NativeBackupBatchPolicy.eligible(listing, draft, dir))
        val chosen = batch.copy(entries = listOf(dir, b))
        val actual = listOf(dir.copy(sizeBytes = 8192), b)
        val next = NativeBackupBatchPolicy.applyVerifiedBasket(listing, draft, chosen, actual)
        check(next.filesystemSources == listOf(dir.path, b.path))
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(listing, draft, chosen, listOf(dir.copy(kind = FilesystemEntryKind.File), b)) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(listing, draft, batch.copy(entries = listOf(dir, child))) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(listing, next, batch.copy(entries = listOf(child))) }.isFailure)
    }
}
