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
    @Test fun incompleteLocalProjectionCannotAdmitBasketBetweenPages() {
        val criteria = DirectoryProjectionCriteria("a", "All", "Name", false, false, emptySet(), null, null, null, null)
        val pending = state.copy(localProjectionCriteria = criteria, projectionLoading = true)
        check(pending.listingCurrent && pending.projectionIncomplete)
        check(!NativeBackupBatchPolicy.available(pending))
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(pending, BackupPlanDraft(), batch) }.isFailure)
        val complete = pending.copy(projectionLoading = false, localProjectionComplete = true)
        check(NativeBackupBatchPolicy.prepareBasket(complete, BackupPlanDraft(), batch) == batch.entries)
    }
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
    @Test fun recoveredBasketIsOnlyAProposalForTheCurrentDraftAndRoute() {
        val draft = BackupPlanDraft()
        val now = 1000L
        val record = PickerInterruptedSession("old-request", PickerRecoveryCodec.draftKey(draft.fingerprint()), now, folder,
            listOf(PickerRecoveredSource(a.path, false, a.sizeBytes, a.modifiedAtEpochMillis),
                PickerRecoveredSource(b.path, false, b.sizeBytes, b.modifiedAtEpochMillis)))
        val fresh = state.copy(requestId = "new-request", listedPath = null, entries = emptyList(), loading = true)
        val recovered = NativeBackupBatchPolicy.recoveryEntries(fresh, draft, record, now)
        check(recovered.map { it.path } == listOf(a.path, b.path))
        val selection = NativeBackupBatch(fresh.requestId, folder, fresh.showHidden, recovered)
        check(runCatching { NativeBackupBatchPolicy.prepareBasket(fresh, draft, selection) }.isFailure)
        val listed = fresh.copy(loading = false, listedPath = folder)
        check(NativeBackupBatchPolicy.applyVerifiedBasket(listed, draft, selection, listOf(a,b)).filesystemSources == listOf(a.path,b.path))
        check(runCatching { NativeBackupBatchPolicy.applyVerifiedBasket(listed, draft, selection, listOf(a,b.copy(sizeBytes = 99))) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh, draft.copy(archiveName = "other"), record, now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh.copy(catalogRefreshing = true), draft, record, now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh.copy(target = FilesystemSelectionTarget.Archive), draft, record, now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh, draft, record.copy(directory = "/storage/ABCD-1234"), now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh, draft, record.copy(entries = listOf(record.entries[0].copy(path = "/data/data/secret/file"))), now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh, draft, record.copy(entries = listOf(record.entries[0].copy(path = "/sdcard/bkx/provider-staging/lease/file"))), now) }.isFailure)
        check(runCatching { NativeBackupBatchPolicy.recoveryEntries(fresh, draft, record, now + PickerRecoveryCodec.MAX_AGE_MS + 1) }.isFailure)
    }
}
