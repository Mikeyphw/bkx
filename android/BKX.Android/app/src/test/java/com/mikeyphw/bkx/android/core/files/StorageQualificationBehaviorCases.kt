package com.mikeyphw.bkx.android.core.files

/** Cross-route scenario tests deliberately use the production policies together.
 * A host JVM cannot attest physical media, provider grants or Android scheduling. */
object StorageQualificationBehaviorCases {
    private val source = FilesystemSelectionTarget.SavedArchiveSource
    private val destination = FilesystemSelectionTarget.SavedArchiveDestination
    private val uuid = "abcd-1234"
    private fun entry(root: String, id: String = uuid, readOnly: Boolean = false): StorageCatalogEntry {
        val endpoint = StorageEndpoint.RemovableVolume(root, id)
        return StorageCatalogEntry("fixture", StorageCapabilityDiscovery.local(endpoint, true, null,
            LocalStorageObservation(exists = true, directory = true, mounted = true, readOnlyMount = readOnly)))
    }
    private fun assertUnavailable(ref: SavedStorageReference, favorite: StorageLocationRef, catalog: List<StorageCatalogEntry>) {
        check(runCatching { SavedStoragePolicy.resolveVolume(ref, catalog) }.isFailure)
        check(StorageLibraryPolicy.resolve(favorite, destination, catalog, null, false).status != LocationStatus.ReadyToCheck)
        check(VolumeBackupTrigger.exactVolume(uuid, catalog, true) == null)
    }
    fun relocationAndReplacement() {
        val old = "/storage/OLD"
        val new = "/storage/NEW"
        val original = listOf(entry(old))
        val identity = SavedStoragePolicy.persistPath("$old/archive", original, true)
        val ref = requireNotNull(SavedStoragePolicy.reference(identity, true))
        val favorite = requireNotNull(StorageLibraryPolicy.folder("$old/archive", original))
        check(favorite.identity == identity)
        val moved = listOf(entry(new))
        check(SavedStoragePolicy.resolveVolume(ref, moved).path == "$new/archive")
        check(StorageLibraryPolicy.resolve(favorite, destination, moved, null, false).path == "$new/archive")
        check(VolumeBackupTrigger.exactVolume(uuid, moved, true)?.mountPath == new)
        for (bad in listOf(emptyList(), listOf(entry(old, "replacement")), listOf(entry(old), entry(new)),
                listOf(entry(new), entry(new, "replacement")), listOf(entry(new, readOnly = true)))) {
            assertUnavailable(ref, favorite, bad)
        }
        val readOnly = listOf(entry(new, readOnly = true))
        check(SavedStoragePolicy.resolveVolume(ref.copy(destination = false), readOnly).path == "$new/archive")
        check(StorageLibraryPolicy.resolve(favorite, source, readOnly, null, false).path == "$new/archive")
    }
    fun claimSurvivesNeitherGenerationChangeNorReplay() {
        val binding = VolumeBackupBinding("job", 1, "a".repeat(64), uuid)
        val old = VolumeAttachment(uuid, "/storage/OLD", 11, 1, 1)
        val moved = VolumeAttachment(uuid, "/storage/NEW", 22, 2, 2)
        val token = "b".repeat(32)
        val waiting = VolumeBackupTrigger.enable(binding, VolumeBackupTrigger.ID_RANGE.first, old)
        check(VolumeBackupTrigger.mounted(waiting, old.root, old, token, 1) == waiting)
        val armed = VolumeBackupTrigger.removed(waiting, old.root, true)
        val queued = VolumeBackupTrigger.mounted(armed, moved.root, moved, token, 2)
        check(queued.phase == VolumeTriggerPhase.Queued)
        check(VolumeBackupTrigger.claim(queued, token, binding, old, 3) == null)
        check(VolumeBackupTrigger.claim(queued, token, binding.copy(revision = 2), moved, 3) == null)
        val running = requireNotNull(VolumeBackupTrigger.claim(queued, token, binding, moved, 3))
        val interrupted = VolumeBackupTrigger.removed(running, moved.root, true)
        check(interrupted.phase == VolumeTriggerPhase.Interrupted)
        check(VolumeBackupTrigger.claim(interrupted, token, binding, moved, 4) == null)
        check(VolumeBackupTrigger.mounted(interrupted, moved.root, moved, "c".repeat(32), 5) == interrupted)
    }
    @JvmStatic fun main(args: Array<String>) {
        relocationAndReplacement()
        claimSurvivesNeitherGenerationChangeNorReplay()
        println("STG16 cross-route regression: PASS (2 groups)")
    }
}
