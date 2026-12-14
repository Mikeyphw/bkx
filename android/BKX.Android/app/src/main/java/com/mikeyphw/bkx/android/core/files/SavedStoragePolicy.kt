package com.mikeyphw.bkx.android.core.files

import java.net.URI

/** Persistent job identity; an observed mount path or an ephemeral lease is never a grant. */
data class SavedStorageReference(val value: String, val destination: Boolean, val uuid: String? = null, val relative: String = "") {
    val provider: Boolean get() = uuid == null
}

data class SavedVolumeResolution(val path: String, val root: String)

object SavedStoragePolicy {
    const val VOLUME_PREFIX = "bkx-volume://"
    const val RESOLUTIONS = "saved_storage_resolutions"
    private val uuidPattern = Regex("[a-z0-9][a-z0-9_-]{0,127}")

    fun reference(value: String, destination: Boolean): SavedStorageReference? {
        if (!value.startsWith(CONTENT_URI_PREFIX) && !value.startsWith(VOLUME_PREFIX)) {
            require(!value.trim().startsWith("content:", true) && !value.trim().startsWith("bkx-volume:", true)) { "Invalid saved storage scheme." }
            return null
        }
        require(value.toByteArray(Charsets.UTF_8).size <= 4096 && value == value.trim() && value.none { it == '\\' || it.isISOControl() }) { "Invalid saved storage identity." }
        if (value.startsWith(CONTENT_URI_PREFIX)) {
            val uri = URI(value)
            require(!uri.rawAuthority.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null && !uri.rawPath.isNullOrBlank()) { "Invalid saved provider identity." }
            require(!destination || isProviderTreeRoot(value)) { "Saved provider destination must be a folder." }
            return SavedStorageReference(value, destination)
        }
        val body = value.removePrefix(VOLUME_PREFIX)
        val uuid = body.substringBefore('/')
        val relative = body.substringAfter('/', "")
        require('/' in body && uuidPattern.matches(uuid) && relative.none { it in "%?#" } &&
            (relative.isEmpty() || relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." })) { "Invalid saved volume identity." }
        return SavedStorageReference(value, destination, uuid, relative)
    }

    fun references(operation: String, sources: List<String>, destination: String?, direction: String?): List<SavedStorageReference> {
        val refs = sources.mapNotNull { reference(it, false) } + listOfNotNull(destination?.let { reference(it, true) })
        require(refs.size <= 128 && refs.distinctBy { it.value }.size == refs.size) { "Saved storage selections must be unique and bounded." }
        refs.forEach { ref ->
            require(operation in setOf("backup.create", "backup.snapshot", "transfer.run")) { "This saved operation does not support persistent storage references." }
            require(!ref.provider || ((!ref.destination || operation == "backup.create") && (ref.destination || operation != "backup.snapshot"))) { "This saved operation cannot safely use that provider route." }
            require(!ref.provider || operation != "transfer.run" || direction == "push") { "Provider sources require a non-destructive push transfer." }
        }
        return refs
    }

    /** Convert only a currently observed, unique public volume. No UUID is guessed from a path. */
    fun persistPath(path: String, catalog: List<StorageCatalogEntry>, destination: Boolean): String {
        if (!RemovableVolumePolicy.isObservedVolumePath(path)) {
            requirePersistablePath(path)
            return path
        }
        val entry = RemovableVolumePolicy.observedSelection(path, catalog)
        val volume = entry?.endpoint as? StorageEndpoint.RemovableVolume
        require(entry != null && volume != null && !volume.privileged && volume.volumeUuid != null && uuidPattern.matches(volume.volumeUuid) && RemovableVolumePolicy.usable(entry, destination) &&
            entry.capabilities[StorageCapability.Read].state != CapabilityState.Unavailable) {
            "Choose a currently accessible volume with a unique UUID; privileged-only or unidentified mounts cannot be saved."
        }
        require(catalog.count { (it.endpoint as? StorageEndpoint.RemovableVolume)?.let { v -> !v.privileged && v.volumeUuid == volume.volumeUuid } == true } == 1) { "Saved volume UUID is ambiguous." }
        require(path == AndroidPathPolicy.canonicalize(path)) { "Select a canonical volume path." }
        val relative = path.removePrefix(volume.mountPath).removePrefix("/")
        return (VOLUME_PREFIX + volume.volumeUuid + "/" + relative).also { reference(it, destination) }
    }

    /** Resolve a UUID using fresh observations. No substitution by mount label or old path. */
    fun resolveVolume(ref: SavedStorageReference, catalog: List<StorageCatalogEntry>): SavedVolumeResolution {
        require(!ref.provider && reference(ref.value, ref.destination) == ref) { "Invalid saved volume reference." }
        val rows = catalog.filter { (it.endpoint as? StorageEndpoint.RemovableVolume)?.let { volume -> !volume.privileged && volume.volumeUuid == ref.uuid } == true }
        val entry = rows.singleOrNull()
        require(RemovableVolumePolicy.usable(entry, ref.destination)) { "Saved USB/SD volume is missing, ambiguous or read-only. Reinsert or reselect it." }
        val volume = requireNotNull(entry).endpoint as StorageEndpoint.RemovableVolume
        require(RemovableVolumePolicy.publicRoot(volume.mountPath) == volume.mountPath &&
            RemovableVolumePolicy.observedSelection(volume.mountPath, catalog) == entry &&
            entry.capabilities[StorageCapability.Read].state != CapabilityState.Unavailable) { "Saved volume observation is contradictory or unreadable." }
        val path = if (ref.relative.isEmpty()) volume.mountPath else volume.mountPath + "/" + ref.relative
        return SavedVolumeResolution(path, volume.mountPath)
    }

    /** Exact reserved namespaces, including the roots themselves. Ordinary user
     * folders named requests or provider-staging are not private BKX leases. */
    fun isPrivateTransientPath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        val canonical = AndroidPathPolicy.canonicalize(path).trimEnd('/') + "/"
        return listOf("/bkx/provider-staging/", "/bkx-provider-output/", "/bkx/requests/").any { it in canonical }
    }

    fun requirePersistablePath(path: String) {
        require(!RemovableVolumePolicy.isObservedVolumePath(path) && !isPrivateTransientPath(path)) {
            "Saved jobs cannot keep a temporary staging path or an unbound removable mount. Reselect it."
        }
    }
}
