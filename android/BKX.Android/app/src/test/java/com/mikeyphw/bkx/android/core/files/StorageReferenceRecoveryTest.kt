package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class StorageReferenceRecoveryTest {
    private val source = FilesystemSelectionTarget.SavedArchiveSource
    private val destination = FilesystemSelectionTarget.SavedArchiveDestination
    private val ref = StorageLocationRef(StorageLocationKind.ProviderTree, "content://provider/tree/opaque")
    private val document = StorageLocationRef(StorageLocationKind.ProviderDocument, "content://provider/document/opaque")
    private val lib = StorageLibrary().pin(ref).visit(document, 1)

    private fun authorize(selected: List<String> = listOf(ref.identity), library: StorageLibrary = lib,
        saved: StorageLocationRef = ref, target: FilesystemSelectionTarget = source,
        kind: PickerProviderKind = PickerProviderKind.Tree, read: Boolean = true, write: Boolean = false,
        persistable: Boolean = true) = StorageReferenceRecovery.requireReauthorization(library, saved, target, selected, kind, read, write, persistable)

    @Test fun sameReferenceCanBeReauthorizedWithoutChangingMembership() {
        authorize()
        authorize(selected = listOf(document.identity), saved = document, kind = PickerProviderKind.Document)
        check(lib.favorites == listOf(ref) && lib.recent.single().ref == document)
    }
    @Test fun changedOrMultipleUrisAreRejected() {
        listOf(emptyList(), listOf("content://provider/tree/other"), listOf(ref.identity, document.identity),
            listOf(ref.identity, ref.identity), listOf(ref.identity + "/document/opaque")).forEach {
            check(runCatching { authorize(selected = it) }.isFailure)
        }
    }
    @Test fun removedReferenceAndUnsupportedRouteAreRejected() {
        check(runCatching { authorize(library = lib.unpin(ref)) }.isFailure)
        check(runCatching { authorize(kind = PickerProviderKind.Document) }.isFailure)
        check(runCatching { authorize(target = FilesystemSelectionTarget.RestoreDestination) }.isFailure)
        check(runCatching { authorize(selected = listOf(document.identity), saved = document, kind = PickerProviderKind.Document, target = destination, write = true) }.isFailure)
    }
    @Test fun grantsMustBePersistentAndDestinationRequiresWrite() {
        check(runCatching { authorize(read = false) }.isFailure)
        check(runCatching { authorize(persistable = false) }.isFailure)
        check(runCatching { authorize(target = destination) }.isFailure)
        authorize(target = destination, write = true)
    }
    @Test fun replacementIsExplicitAndPreservesUnrelatedReferences() {
        val local = StorageLocationRef(StorageLocationKind.Local, "/storage/emulated/0/Photos")
        val previous = lib.pin(document)
        val changed = StorageReferenceRecovery.replace(previous, ref, local)
        check(changed.favorites == listOf(local, document) && changed.recent == previous.recent)
        check(StorageReferenceRecovery.replace(previous, ref, document).favorites == listOf(document))
        check(runCatching { StorageReferenceRecovery.replace(previous.unpin(ref), ref, local) }.isFailure)
        check(runCatching { StorageReferenceRecovery.replace(previous, ref, ref) }.isFailure)
    }
    @Test fun actionsAreStatusAndTargetBound() {
        check(StorageReferenceRecovery.canReauthorize(ref, source, LocationStatus.GrantMissing))
        check(StorageReferenceRecovery.canReauthorize(ref, destination, LocationStatus.ReadOnly))
        check(!StorageReferenceRecovery.canReauthorize(ref, source, LocationStatus.ReadyToCheck))
        check(!StorageReferenceRecovery.canReauthorize(ref, source, LocationStatus.RefreshRequired))
        check(!StorageReferenceRecovery.canReauthorize(ref, FilesystemSelectionTarget.RestoreDestination, LocationStatus.GrantMissing))
        val volume = StorageLocationRef(StorageLocationKind.Volume, "bkx-volume://abcd/photos")
        check(!StorageReferenceRecovery.canReauthorize(volume, source, LocationStatus.GrantMissing))
        check(StorageReferenceRecovery.guidance(LocationStatus.VolumeUnavailable)?.contains("original volume") == true)
    }
    @Test fun explicitMissingGrantOverridesUnknownCapabilities() {
        val row = StorageCatalogEntry("Provider", StorageCapabilityReport(StorageEndpoint.SafTree(ref.identity), emptyMap()),
            PersistedGrantObservation(false, false))
        check(StorageLibraryPolicy.resolve(ref, source, listOf(row), null, false).status == LocationStatus.GrantMissing)
        val readOnly = row.copy(persistedGrant = PersistedGrantObservation(true, false))
        check(StorageLibraryPolicy.resolve(ref, destination, listOf(readOnly), null, false).status == LocationStatus.ReadOnly)
    }
    @Test fun ambiguousLocalRootsAndReadOnlyRemoteAreNotAdmitted() {
        val local = StorageLocationRef(StorageLocationKind.Local, "/storage/emulated/0/Photos")
        val row = StorageCatalogEntry("Shared", StorageCapabilityReport(StorageEndpoint.NativePath("/storage/emulated/0"), emptyMap()))
        check(StorageLibraryPolicy.resolve(local, source, listOf(row, row.copy(label = "Duplicate")), null, false).status == LocationStatus.Unknown)
        val remote = StorageLocationRef(StorageLocationKind.Remote, "rclone://test/photos")
        val remoteRow = StorageCatalogEntry("Remote", StorageCapabilityReport(StorageEndpoint.Rclone("rclone://test"), mapOf(
            StorageCapability.Write to CapabilityAssessment(CapabilityState.Unavailable, "Read only"))))
        check(StorageLibraryPolicy.resolve(remote, destination, listOf(remoteRow), null, false).status == LocationStatus.ReadOnly)
    }
}
