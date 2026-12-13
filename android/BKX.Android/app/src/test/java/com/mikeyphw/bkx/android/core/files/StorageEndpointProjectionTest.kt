package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.archives.ArchiveLocation
import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.repositories.RepositorySpecs
import com.mikeyphw.bkx.android.core.restore.RestoreDestinationSelection
import com.mikeyphw.bkx.android.core.transfer.TransferEndpoint
import com.mikeyphw.bkx.android.storage.StorageLocation
import com.mikeyphw.bkx.android.storage.StorageLocationKind
import org.junit.Test

class StorageEndpointProjectionTest {
    @Test fun legacyPathsStayDistinctFromProviderOrigins() {
        val uri = "content://documents/tree/abc%3A"
        val path = "/storage/emulated/0/bkx/staged"
        val source = BackupSourceSelection("a", "source", path, uri)
        check(source.storageEndpoint == StorageEndpoint.SafTree(uri))
        check(source.engineEndpoint == StorageEndpoint.NativePath(path))
        check(source.filesystemPath == path && source.originalUri == uri)
        check(BackupSourceSelection.chroot("debian").storageEndpoint == null)
        check(BackupDestinationSelection("a", "dest", "/data/adb/backup").storageEndpoint == StorageEndpoint.PrivilegedPath("/data/adb/backup"))
        val remote = "rclone://remote/backup"
        check(ArchiveLocation("a", "archive", remote).storageEndpoint == StorageEndpoint.Rclone(remote))
        check(TransferEndpoint("a", "remote", remote).storageEndpoint == StorageEndpoint.Rclone(remote))
        check(RestoreDestinationSelection("a", "dest", path).storageEndpoint == StorageEndpoint.NativePath(path))
        check(RepositorySpecs.rclone("repo", "remote", remote).storageEndpoint == StorageEndpoint.Rclone(remote))
        check(RepositorySpecs.local("repo", "local", path).storageEndpoint == StorageEndpoint.NativePath(path))
    }

    @Test fun listingEvidenceIsBoundToTheCurrentOpenPath() {
        val state = FilesystemBrowserUiState(open = true, currentPath = "/storage/emulated/0")
        fun listState(value: FilesystemBrowserUiState) = value.storageCapabilities!![StorageCapability.List].state
        check(listState(state) == CapabilityState.Unknown)
        val listed = state.copy(listedPath = state.currentPath)
        check(listState(listed) == CapabilityState.Available)
        check(listState(listed.copy(currentPath = "/storage/other")) == CapabilityState.Unknown)
        check(listState(listed.copy(loading = true)) == CapabilityState.Unknown)
        check(listState(listed.copy(open = false)) == CapabilityState.Unknown)
        check(listState(listed.copy(error = "denied")) == CapabilityState.Unknown)
        check(listState(listed.copy(listedPath = null)) == CapabilityState.Unknown)
        check(listed.storageCapabilities!![StorageCapability.Write].state == CapabilityState.Unknown)
    }

    @Test fun providerAndVolumeIdentitiesRetainOnlyObservedEvidence() {
        val uri = "content://documents/document/a"
        val stage = ProviderStagedItem(uri, "file", "/storage/emulated/0/bkx/staged", UserSelectionKind.Document, 1, 10, leaseId = "lease", leaseExpiresAtEpochMillis = 1)
        check(stage.storageEndpoint == StorageEndpoint.SafDocument(uri))
        check(stage.engineEndpoint == StorageEndpoint.NativePath(stage.stagedPath))
        check(stage.stagingCapabilities[StorageCapability.Read].state == CapabilityState.Available)
        check(stage.stagingCapabilities[StorageCapability.Write].state == CapabilityState.Unavailable)
        val volume = StorageLocation("volume", "USB/SD", "/storage/1234", StorageLocationKind.Removable, false, volumeUuid = "1234", mounted = true)
        check(volume.storageEndpoint == StorageEndpoint.RemovableVolume(volume.path, "1234"))
        check((volume.copy(volumeUuid = null).storageEndpoint as StorageEndpoint.RemovableVolume).volumeUuid == null)
    }
}
