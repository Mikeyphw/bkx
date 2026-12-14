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
        return (entry.endpoint as StorageEndpoint.RemovableVolume).takeIf { RemovableVolumePolicy.publicRoot(it.mountPath) == it.mountPath }
    }

    /** Bounded exact mountpoint lookup; stacked/escaped/ambiguous entries refuse. */
    fun mountId(root: String, lines: List<String>): Long? {
        if (RemovableVolumePolicy.publicRoot(root) != root || lines.size > 8192 || root.any { it.isWhitespace() || it == '\\' }) return null
        val rows = lines.map { it.split(' ') }.filter { it.size >= 10 && it[4] == root }
        val row = rows.singleOrNull() ?: return null
        if (row.indexOf("-") < 6) return null
        return row[0].toLongOrNull()?.takeIf { it > 0 }
    }
}
