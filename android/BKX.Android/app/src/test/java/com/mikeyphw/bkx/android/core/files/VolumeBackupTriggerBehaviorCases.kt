package com.mikeyphw.bkx.android.core.files

object VolumeBackupTriggerBehaviorCases {
    private val binding = VolumeBackupBinding("photos", 4, "a".repeat(64), "abcd-1234")
    private val mount = VolumeAttachment(binding.uuid, "/storage/ABCD-1234", 44, 20, 2)
    private val nextMount = mount.copy(mountId = 45)
    private val token = "b".repeat(32)
    private val id = VolumeBackupTrigger.ID_RANGE.first
    private fun enabled() = VolumeBackupTrigger.enable(binding, id, mount)
    private fun armed() = VolumeBackupTrigger.removed(enabled(), mount.root, true)
    private fun queued() = VolumeBackupTrigger.mounted(armed(), mount.root, nextMount, token, 1000)
    private fun claimed() = checkNotNull(VolumeBackupTrigger.claim(queued(), token, binding, nextMount, 1001))
    private fun catalog(uuid: String = binding.uuid, root: String = mount.root, read: Boolean = true, write: Boolean = true, privileged: Boolean = false): StorageCatalogEntry {
        val endpoint = StorageEndpoint.RemovableVolume(root, uuid, privileged = privileged)
        return StorageCatalogEntry("removable", StorageCapabilityReport(endpoint, mapOf(
            StorageCapability.Metadata to CapabilityAssessment(CapabilityState.Available, "test"),
            StorageCapability.Read to CapabilityAssessment(if (read) CapabilityState.Available else CapabilityState.Unavailable, "test"),
            StorageCapability.List to CapabilityAssessment(if (read) CapabilityState.Available else CapabilityState.Unavailable, "test"),
            StorageCapability.Write to CapabilityAssessment(if (write) CapabilityState.Available else CapabilityState.Unavailable, "test"),
        )))
    }
    fun optInAndRemoval() {
        val first = enabled()
        check(first.phase == VolumeTriggerPhase.WaitingForRemoval)
        check(VolumeBackupTrigger.mounted(first, mount.root, mount, token, 1) == first)
        check(VolumeBackupTrigger.removed(first, "/storage/OTHER", true) == first)
        check(VolumeBackupTrigger.removed(first, mount.root, false) == first)
        check(armed().phase == VolumeTriggerPhase.Armed && armed().attachment == null)
    }
    fun matchingAndDuplicateEvents() {
        val ready = armed()
        check(VolumeBackupTrigger.mounted(ready, mount.root, null, token, 1) == ready)
        check(VolumeBackupTrigger.mounted(ready, mount.root, mount.copy(uuid = "wrong"), token, 1) == ready)
        check(VolumeBackupTrigger.mounted(ready, "/storage/OTHER", mount, token, 1) == ready)
        check(queued().phase == VolumeTriggerPhase.Queued)
        check(VolumeBackupTrigger.mounted(queued(), mount.root, nextMount, "c".repeat(32), 2_000) == queued())
        val relocated = nextMount.copy(root = "/storage/RELOCATED")
        check(VolumeBackupTrigger.mounted(ready, relocated.root, relocated, token, 1).attachment == relocated)
    }
    fun revisionGenerationAndTimeout() {
        val q = queued()
        check(VolumeBackupTrigger.claim(q, token, binding.copy(revision = 5), nextMount, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, binding.copy(fingerprint = "d".repeat(64)), nextMount, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, null, nextMount, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, binding, null, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, binding, mount, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, binding, nextMount.copy(inode = 4), 1001) == null)
        check(VolumeBackupTrigger.claim(q, "c".repeat(32), binding, nextMount, 1001) == null)
        check(VolumeBackupTrigger.claim(q, token, binding, nextMount, 999) == null)
        check(VolumeBackupTrigger.claim(q, token, binding, nextMount, 1000 + VolumeBackupTrigger.MAX_WAIT_MS + 1) == null)
        check(claimed().phase == VolumeTriggerPhase.Running)
        check(VolumeBackupTrigger.claim(claimed(), token, binding, nextMount, 1001) == null)
    }
    fun removalAndInterruption() {
        val q = queued()
        check(VolumeBackupTrigger.removed(q, mount.root, true) == armed())
        val active = claimed()
        val interrupted = VolumeBackupTrigger.removed(active, mount.root, true)
        check(interrupted.phase == VolumeTriggerPhase.Interrupted)
        check(VolumeBackupTrigger.finish(interrupted, token, true) == interrupted)
        check(VolumeBackupTrigger.removed(interrupted, mount.root, true) == interrupted)
        check(VolumeBackupTrigger.mounted(interrupted, mount.root, nextMount, token, 2_000) == interrupted)
        check(VolumeBackupTrigger.finish(q, token, false).phase == VolumeTriggerPhase.Interrupted)
        val complete = VolumeBackupTrigger.finish(active, token, true)
        check(complete.phase == VolumeTriggerPhase.WaitingForRemoval && complete.token == null)
        check(VolumeBackupTrigger.mounted(complete, mount.root, nextMount, token, 2_000) == complete)
        check(VolumeBackupTrigger.removed(complete, mount.root, true).phase == VolumeTriggerPhase.Armed)
    }
    fun unavailableAndAmbiguousVolumes() {
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog()), true)?.mountPath == mount.root)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, emptyList(), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog("other")), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(), catalog(root = "/storage/OTHER")), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(write = false)), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(write = false)), false) != null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(read = false)), false) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(privileged = true)), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(catalog(), catalog(uuid = "replacement")), true) == null)
    }
    fun productionDiscoveryIntegration() {
        val endpoint = StorageEndpoint.RemovableVolume(mount.root, binding.uuid)
        fun observed(route: Boolean = true, read: Boolean = true, write: Boolean = true, mounted: Boolean = true, readOnly: Boolean = false) =
            StorageCatalogEntry("observed", StorageCapabilityDiscovery.local(endpoint, route, null,
                LocalStorageObservation(exists = true, directory = true, readable = read, writable = write, mounted = mounted, readOnlyMount = readOnly)))
        val live = observed()
        check(live.capabilities[StorageCapability.Read].state == CapabilityState.Unknown)
        check(live.capabilities[StorageCapability.Write].state == CapabilityState.Unknown)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(live), true) == endpoint)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(observed(route = false)), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(observed(read = false)), false) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(observed(write = false)), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(observed(readOnly = true)), true) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(observed(mounted = false)), false) == null)
        check(VolumeBackupTrigger.exactVolume(binding.uuid, listOf(StorageCatalogEntry("unknown", StorageCapabilityReport(endpoint))), false) == null)
    }
    fun mountIdentityParserAndInvalidState() {
        val row = "44 22 0:19 / ${mount.root} rw - fuse /dev/fuse rw"
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row)) == 44L)
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row, row.replaceFirst("44", "45"))) == null)
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row.replace(mount.root, "${mount.root}-other"))) == null)
        check(VolumeBackupTrigger.mountId(mount.root, listOf("bad row")) == null)
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row.replace("44 22", "bad 22"))) == null)
        val unrelated = row.replace(mount.root, "/other")
        check(VolumeBackupTrigger.mountAbsent(mount.root, listOf(unrelated)))
        check(!VolumeBackupTrigger.mountAbsent(mount.root, emptyList()))
        check(!VolumeBackupTrigger.mountAbsent(mount.root, listOf(row)))
        check(!VolumeBackupTrigger.mountAbsent(mount.root, listOf(unrelated, "bad row")))
        check(!VolumeBackupTrigger.mountAbsent(mount.root, listOf(unrelated, unrelated)))
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row, "44 22 0:19 / ${mount.root}")) == null)
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row.replace("0:19", "invalid"))) == null)
        check(VolumeBackupTrigger.mountId(mount.root, listOf(row.replace("rw -", "rw shared:4 -"))) == 44L)
        check(runCatching { enabled().copy(phase = VolumeTriggerPhase.Armed) }.isFailure)
        check(runCatching { queued().copy(token = null) }.isFailure)
        check(runCatching { enabled().copy(schedulerId = 1) }.isFailure)
        check(runCatching { mount.copy(root = "/storage/emulated/0") }.isFailure)
    }
    fun uncertainPersistenceFence() {
        val healthy = VolumeTriggerWriteFence()
        healthy.commit { true }
        healthy.checkReadable()
        for (write in listOf<() -> Boolean>({ false }, { error("uncertain commit") })) {
            val fence = VolumeTriggerWriteFence()
            check(runCatching { fence.commit(write) }.isFailure)
            check(runCatching { fence.checkReadable() }.isFailure)
            var retried = false
            check(runCatching { fence.commit { retried = true; true } }.isFailure)
            check(!retried)
        }
    }
    @JvmStatic fun main(args: Array<String>) {
        optInAndRemoval(); matchingAndDuplicateEvents(); revisionGenerationAndTimeout()
        removalAndInterruption(); unavailableAndAmbiguousVolumes(); productionDiscoveryIntegration(); mountIdentityParserAndInvalidState(); uncertainPersistenceFence()
        println("STG13/STG15 authorized volume backup trigger: 8 groups PASS")
    }
}
