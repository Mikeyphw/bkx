package com.mikeyphw.bkx.android.core.files

import java.util.Locale

/** Observations from Android's public StorageVolume API, not a raw USB device or root mount. */
enum class VolumeMountState { ReadWrite, ReadOnly, Unavailable }
enum class VolumeObservationSource { StorageVolume, AppExternalDirectory }

data class RemovableMountObservation(
    val path: String,
    val uuid: String?,
    val label: String,
    val state: VolumeMountState,
    val source: VolumeObservationSource,
)

data class DiscoveredRemovableMount(
    val id: String,
    val endpoint: StorageEndpoint.RemovableVolume,
    val label: String,
    val state: VolumeMountState,
)

/** A current observation from the authenticated root engine, not a persistent UUID. */
data class PrivilegedMountObservation(val path: String, val identity: String, val access: String, val filesystem: String, val freeBytes: Long? = null, val maxFileBytes: Long? = null)

object RemovableVolumePolicy {
    const val PRIVILEGED_ROOT = "/mnt/media_rw"
    const val PRIVILEGED_CAPABILITY = "storage.privileged_mounts"
    const val PRIVILEGED_IDENTITY_FIELD = "privileged_mount_identity"

    fun privilegedRoot(path: String): String? {
        if (path.length > 4096 || path != path.trim() || path.any { it.isISOControl() || it == '\\' }) return null
        val name = path.removePrefix("$PRIVILEGED_ROOT/")
        if (name == path || name.isBlank() || '/' in name || name in setOf(".", "..")) return null
        return path
    }

    fun isPrivilegedVolumePath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        val normalized = AndroidPathPolicy.canonicalize(path)
        return normalized == PRIVILEGED_ROOT || normalized.startsWith("$PRIVILEGED_ROOT/")
    }

    fun isObservedVolumePath(path: String): Boolean = isPublicVolumePath(path) || isPrivilegedVolumePath(path)

    fun privilegedCatalog(observations: List<PrivilegedMountObservation>, rootAvailable: Boolean): List<StorageCatalogEntry> {
        if (!rootAvailable) return emptyList()
        val paths = observations.groupingBy { it.path }.eachCount()
        val identities = observations.groupingBy { it.identity }.eachCount()
        val filesystems = setOf("vfat", "exfat", "ntfs", "ntfs3", "fuseblk", "ext2", "ext3", "ext4", "f2fs", "iso9660", "udf")
        return observations.filter { row ->
            privilegedRoot(row.path) != null && row.identity.matches(Regex("[a-f0-9]{64}")) &&
                row.access in setOf("rw", "ro") && row.filesystem in filesystems &&
                paths[row.path] == 1 && identities[row.identity] == 1
        }.sortedBy { it.path }.map { row ->
            val endpoint = StorageEndpoint.RemovableVolume(row.path, null, privileged = true, mountIdentity = row.identity)
            val readOnly = row.access == "ro"
            val limit = if (row.filesystem == "vfat") 4_294_967_295L else row.maxFileBytes?.takeIf { it > 0 }
            StorageCatalogEntry("Privileged mounted storage · ${row.path.substringAfterLast('/')} · ${if (readOnly) "read-only" else "mounted"}",
                StorageCapabilityDiscovery.local(endpoint, true, AndroidPathPolicy.restrictedWriteReason(row.path),
                    LocalStorageObservation(exists = true, directory = true, mounted = true, readOnlyMount = readOnly, freeBytes = row.freeBytes?.takeIf { it >= 0 }, maxFileBytes = limit, filesystemType = row.filesystem, posixMetadataUnavailable = row.filesystem in setOf("vfat", "exfat"))))
        }
    }

    /** Only observed, public Android volume roots. Never infer /mnt/media_rw or /dev paths. */
    fun publicRoot(path: String): String? {
        if (path.length > 4096 || path.any { it.isISOControl() || it == '\\' } || path != path.trim()) return null
        val name = path.removePrefix("/storage/")
        if (name == path || name.isBlank() || '/' in name || name in setOf(".", "..") ||
            name.lowercase(Locale.ROOT) in setOf("emulated", "self", "sdcard", "sdcard0")) return null
        return path
    }

    /** A fallback directory must belong to this application, not another package or arbitrary substring. */
    fun externalDirectoryRoot(path: String, packageName: String): String? {
        if (packageName.isBlank() || packageName.any { it == '/' || it == '\\' || it.isISOControl() }) return null
        val suffix = "/Android/data/$packageName/files"
        return path.takeIf { it.endsWith(suffix) }?.removeSuffix(suffix)?.let(::publicRoot)
    }

    private fun uuid(value: String?): String? = value?.takeIf {
        it.isNotBlank() && it.length <= 128 && it == it.trim() && it.none { c -> c.isISOControl() || c == '/' || c == '\\' }
    }?.lowercase(Locale.ROOT)

    fun discover(observations: List<RemovableMountObservation>): List<DiscoveredRemovableMount> {
        val mounts = observations.mapNotNull { row ->
            publicRoot(row.path)?.let { row.copy(path = it, uuid = uuid(row.uuid)) }
        }.groupBy { it.path }.map { (_, rows) ->
            // A legacy app-directory record must not turn a known disconnected or read-only volume into a writable one.
            val primary = rows.filter { it.source == VolumeObservationSource.StorageVolume }.ifEmpty { rows }
            val first = primary.sortedBy { it.label }.first()
            val conflict = rows.mapNotNull { it.uuid }.distinct().size > 1 ||
                primary.map { it.state }.distinct().size > 1
            val state = if (conflict) VolumeMountState.Unavailable else first.state
            first.copy(uuid = if (conflict) null else primary.mapNotNull { it.uuid }.distinct().singleOrNull(), state = state)
        }
        val uuidCounts = mounts.mapNotNull { it.uuid }.groupingBy { it }.eachCount()
        return mounts.sortedBy { it.path }.map { row ->
            val identity = row.uuid?.takeIf { uuidCounts[it] == 1 }
            val label = row.label.filterNot { it.isISOControl() }.trim().take(100).ifBlank { "Removable storage" }
            val status = when (row.state) {
                VolumeMountState.ReadWrite -> "mounted"
                VolumeMountState.ReadOnly -> "read-only"
                VolumeMountState.Unavailable -> "unavailable"
            }
            DiscoveredRemovableMount(
                id = if (identity == null) "removable:path:${row.path}" else "removable:uuid:$identity",
                // Duplicate UUIDs are deliberately not usable as unique volume identities.
                endpoint = StorageEndpoint.RemovableVolume(row.path, identity),
                label = "USB / SD · $label · $status",
                state = row.state,
            )
        }
    }

    fun containingMount(path: String, catalog: List<StorageCatalogEntry>): StorageCatalogEntry? {
        if (!path.startsWith('/')) return null
        val normalized = AndroidPathPolicy.canonicalize(path)
        return catalog.filter { entry ->
            val mount = entry.endpoint as? StorageEndpoint.RemovableVolume ?: return@filter false
            normalized == mount.mountPath || normalized.startsWith(mount.mountPath + "/")
        }.maxByOrNull { (it.endpoint as StorageEndpoint.RemovableVolume).mountPath.length }
    }

    /** An interactive selection must match exactly one observed mount or public non-removable
     * volume. Unobserved removable-shaped paths cannot acquire a route by guessing. */
    fun observedSelection(path: String, catalog: List<StorageCatalogEntry>): StorageCatalogEntry? {
        if (!isObservedVolumePath(path)) return null
        val normalized = AndroidPathPolicy.canonicalize(path)
        return catalog.filter { entry ->
            val root = when (val endpoint = entry.endpoint) {
                is StorageEndpoint.RemovableVolume -> endpoint.mountPath
                is StorageEndpoint.NativePath -> publicRoot(endpoint.path)
                else -> null
            } ?: return@filter false
            normalized == root || normalized.startsWith("$root/")
        }.singleOrNull()
    }

    fun isPublicVolumePath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        val normalized = AndroidPathPolicy.canonicalize(path)
        return normalized.startsWith("/storage/") && publicRoot("/storage/" + normalized.removePrefix("/storage/").substringBefore('/')) != null
    }

    /** Keep removed roots unavailable during this picker session; do not guess a new mount path. */
    fun reconcileCatalog(previous: List<StorageCatalogEntry>, fresh: List<StorageCatalogEntry>): List<StorageCatalogEntry> {
        val freshPaths = fresh.mapNotNull { (it.endpoint as? StorageEndpoint.RemovableVolume)?.mountPath }.toSet()
        val disconnected = previous.filter { entry ->
            val mount = entry.endpoint as? StorageEndpoint.RemovableVolume ?: return@filter false
            mount.mountPath !in freshPaths
        }.map { entry ->
            val endpoint = entry.endpoint as StorageEndpoint.RemovableVolume
            StorageCatalogEntry("${if (endpoint.privileged) "Privileged mounted storage" else "USB / SD"} · ${endpoint.mountPath} · disconnected", StorageCapabilityDiscovery.local(
                endpoint, false, null, LocalStorageObservation(mounted = false),
            ))
        }
        return fresh + disconnected.distinctBy { it.endpoint }
    }

    fun sameAccess(before: StorageCatalogEntry?, after: StorageCatalogEntry?): Boolean {
        if (before == null || after == null) return before == null && after == null
        return before.endpoint == after.endpoint &&
            listOf(StorageCapability.List, StorageCapability.Write).all { before.capabilities[it].state == after.capabilities[it].state }
    }

    fun usable(entry: StorageCatalogEntry?, destination: Boolean): Boolean = entry != null &&
        entry.capabilities[StorageCapability.List].state != CapabilityState.Unavailable &&
        (!destination || entry.capabilities[StorageCapability.Write].state != CapabilityState.Unavailable)
}
