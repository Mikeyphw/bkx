package com.mikeyphw.bkx.android.core.files

/** An opt-in is bound to one exact job revision and one public volume UUID.
 * A mount broadcast is a hint, never the device identity or an execution grant. */
internal data class VolumeBackupBinding(val jobId: String, val revision: Long, val fingerprint: String, val uuid: String) {
    init {
        require(jobId.matches(Regex("[a-z0-9][a-z0-9._-]{0,127}")) && revision > 0)
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
        require(SavedStoragePolicy.reference("bkx-volume://$uuid/", false)?.uuid == uuid)
    }
}

internal data class VolumeAttachment(val uuid: String, val root: String, val mountId: Long, val device: Long, val inode: Long) {
    init {
        require(SavedStoragePolicy.reference("bkx-volume://$uuid/", false)?.uuid == uuid)
        require(RemovableVolumePolicy.publicRoot(root) == root && mountId > 0 && inode > 0)
    }
}

internal enum class VolumeTriggerPhase { WaitingForRemoval, Armed, Queued, Running, Interrupted }

internal data class VolumeTriggerRule(
    val binding: VolumeBackupBinding,
    val schedulerId: Int,
    val phase: VolumeTriggerPhase,
    val attachment: VolumeAttachment?,
    val token: String? = null,
    val issuedElapsedMs: Long = 0,
) {
    init {
        require(schedulerId in VolumeBackupTrigger.ID_RANGE)
        require(attachment == null || attachment.uuid == binding.uuid)
        require((phase == VolumeTriggerPhase.Armed) == (attachment == null))
        require((phase in setOf(VolumeTriggerPhase.Queued, VolumeTriggerPhase.Running, VolumeTriggerPhase.Interrupted)) == (token != null))
        require(token == null || token.matches(Regex("[a-f0-9]{32}")))
        require(issuedElapsedMs >= 0)
    }
}

internal object VolumeBackupTrigger {
    val ID_RANGE = 0x50000001..0x5000ffff
    const val MAX_RULES = 64
    const val MAX_WAIT_MS = 120_000L

    /** Enabling on an attached drive never launches an immediate backup. */
    fun enable(binding: VolumeBackupBinding, id: Int, observed: VolumeAttachment): VolumeTriggerRule =
        VolumeTriggerRule(binding, id, VolumeTriggerPhase.WaitingForRemoval, observed)

    fun mounted(rule: VolumeTriggerRule, eventRoot: String, observed: VolumeAttachment?, token: String, now: Long): VolumeTriggerRule {
        if (rule.phase != VolumeTriggerPhase.Armed || observed == null || observed.uuid != rule.binding.uuid || observed.root != eventRoot) return rule
        return rule.copy(phase = VolumeTriggerPhase.Queued, attachment = observed, token = token, issuedElapsedMs = now)
    }

    /** Only an independently observed absence of the authorized UUID rearms.
     * A removal during a claimed run requires explicit review, never a retry. */
    fun removed(rule: VolumeTriggerRule, eventRoot: String, absent: Boolean): VolumeTriggerRule {
        if (!absent || rule.attachment?.root != eventRoot) return rule
        return when (rule.phase) {
            VolumeTriggerPhase.WaitingForRemoval, VolumeTriggerPhase.Queued -> rule.copy(phase = VolumeTriggerPhase.Armed, attachment = null, token = null, issuedElapsedMs = 0)
            VolumeTriggerPhase.Running -> rule.copy(phase = VolumeTriggerPhase.Interrupted)
            else -> rule
        }
    }

    /** Claim must be durably committed BEFORE invoking the saved-job gateway. */
    fun claim(rule: VolumeTriggerRule, token: String, binding: VolumeBackupBinding?, observed: VolumeAttachment?, now: Long): VolumeTriggerRule? {
        if (rule.phase != VolumeTriggerPhase.Queued || rule.token != token || rule.binding != binding || rule.attachment != observed ||
            now < rule.issuedElapsedMs || now - rule.issuedElapsedMs > MAX_WAIT_MS) return null
        return rule.copy(phase = VolumeTriggerPhase.Running)
    }

    fun finish(rule: VolumeTriggerRule, token: String, success: Boolean): VolumeTriggerRule {
        if (rule.token != token || rule.phase !in setOf(VolumeTriggerPhase.Running, VolumeTriggerPhase.Queued)) return rule
        return if (success) rule.copy(phase = VolumeTriggerPhase.WaitingForRemoval, token = null, issuedElapsedMs = 0)
        else rule.copy(phase = VolumeTriggerPhase.Interrupted)
    }

    /** No raw USB serial, volume label, symlink or path-only matching. */
    fun exactVolume(uuid: String, catalog: List<StorageCatalogEntry>, write: Boolean): StorageEndpoint.RemovableVolume? {
        val entries = catalog.filter { (it.endpoint as? StorageEndpoint.RemovableVolume)?.let { v -> !v.privileged && v.volumeUuid == uuid } == true }
        val entry = entries.singleOrNull() ?: return null
        // Discovery deliberately leaves positive permission predicates advisory. Require
        // observed metadata and reject negative route evidence; the platform observer
        // must independently check the actual directory, permissions and mount generation.
        if (entry.capabilities[StorageCapability.Metadata].state != CapabilityState.Available ||
            entry.capabilities[StorageCapability.List].state == CapabilityState.Unavailable ||
            entry.capabilities[StorageCapability.Read].state == CapabilityState.Unavailable ||
            (write && entry.capabilities[StorageCapability.Write].state == CapabilityState.Unavailable)) return null
        return (entry.endpoint as StorageEndpoint.RemovableVolume).takeIf {
            RemovableVolumePolicy.publicRoot(it.mountPath) == it.mountPath &&
                RemovableVolumePolicy.observedSelection(it.mountPath, catalog) == entry
        }
    }

    /** Parse the bounded kernel roster before treating a missing row as absence.
     * A malformed or duplicate-ID table is unknown, not a removal observation. */
    private fun mountRoster(root: String, lines: List<String>): List<Long>? {
        if (RemovableVolumePolicy.publicRoot(root) != root || lines.isEmpty() || lines.size > 8192 || root.any { it.isWhitespace() || it == '\\' }) return null
        val ids = mutableSetOf<Long>()
        val matches = mutableListOf<Long>()
        for (line in lines) {
            val row = line.split(' ')
            if (row.size < 10 || row.any { it.isEmpty() }) return null
            val separator = row.indexOf("-")
            if (separator < 6 || separator != row.size - 4) return null
            val id = row[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
            if (row[1].toLongOrNull()?.let { it > 0 } != true || !row[2].matches(Regex("[0-9]+:[0-9]+")) || !row[3].startsWith('/') || !row[4].startsWith('/') || !ids.add(id)) return null
            if (row[4] == root) matches += id
        }
        return matches
    }

    /** Stacked mountpoints cannot authorize an attachment or prove absence. */
    fun mountId(root: String, lines: List<String>): Long? = mountRoster(root, lines)?.singleOrNull()
    fun mountAbsent(root: String, lines: List<String>): Boolean = mountRoster(root, lines)?.isEmpty() == true
}

/** A failed SharedPreferences commit can still change its memory cache. Both
 * false and exceptional results fence further authorization in this process. */
internal class VolumeTriggerWriteFence {
    private var failed = false
    fun checkReadable() = check(!failed) { "Volume trigger persistence is uncertain; restart and review." }
    fun commit(write: () -> Boolean) {
        checkReadable()
        try {
            check(write()) { "Could not persist the volume trigger. No job was authorized." }
        } catch (error: Exception) {
            failed = true
            throw error
        }
    }
}
