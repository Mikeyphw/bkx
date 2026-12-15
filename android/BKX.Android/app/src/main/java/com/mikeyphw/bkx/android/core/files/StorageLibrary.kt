package com.mikeyphw.bkx.android.core.files

import kotlinx.serialization.Serializable

/** A bookmark is an identity, never an authorization or a saved mount observation. */
@Serializable
enum class StorageLocationKind { Local, Privileged, Volume, ProviderTree, ProviderDocument, Remote }

@Serializable
data class StorageLocationRef(val kind: StorageLocationKind, val identity: String) {
    init {
        require(identity.length in 1..4096 && identity == identity.trim() && identity.none { it.isISOControl() || it == '\\' })
        when (kind) {
            StorageLocationKind.Local, StorageLocationKind.Privileged -> {
                require(identity.startsWith('/') && identity == AndroidPathPolicy.canonicalize(identity))
                require(!RemovableVolumePolicy.isObservedVolumePath(identity))
                SavedStoragePolicy.requirePersistablePath(identity)
                require((AndroidPathPolicy.storageEndpoint(identity) is StorageEndpoint.PrivilegedPath) == (kind == StorageLocationKind.Privileged))
            }
            StorageLocationKind.Volume -> require(SavedStoragePolicy.reference(identity, false)?.uuid != null)
            StorageLocationKind.ProviderTree, StorageLocationKind.ProviderDocument -> {
                require(SavedStoragePolicy.reference(identity, false)?.provider == true)
                require(isProviderTreeRoot(identity) == (kind == StorageLocationKind.ProviderTree))
            }
            StorageLocationKind.Remote -> {
                require(StorageEndpoint.Rclone(identity).location == identity)
                require(StoragePickerPolicy.acceptsPath(FilesystemSelectionTarget.BackupArchiveDestination, identity))
            }
        }
    }
    override fun toString() = "StorageLocationRef(kind=$kind, identity=redacted)"
    val displayName: String get() = when (kind) {
        StorageLocationKind.ProviderTree, StorageLocationKind.ProviderDocument -> {
            val uri = java.net.URI(identity)
            val label = uri.path.orEmpty().substringAfterLast('/').filterNot { it.isISOControl() }.take(100)
            (if (kind == StorageLocationKind.ProviderTree) "Provider folder" else "Provider document") + " · " + uri.host.orEmpty().take(100) + " · " + label
        }
        StorageLocationKind.Volume -> "USB / SD · " + identity.removePrefix(SavedStoragePolicy.VOLUME_PREFIX)
        else -> identity
    }
}

@Serializable
data class StorageLocationVisit(val ref: StorageLocationRef, val at: Long) { init { require(at >= 0) } }

@Serializable
data class StorageLibrary(val favorites: List<StorageLocationRef> = emptyList(), val recent: List<StorageLocationVisit> = emptyList()) {
    init {
        require(favorites.size <= MAX_FAVORITES && favorites.distinct().size == favorites.size)
        require(recent.size <= MAX_RECENT && recent.distinctBy { it.ref }.size == recent.size)
    }
    fun pin(ref: StorageLocationRef, replace: StorageLocationRef? = null): StorageLibrary {
        require(replace == null || replace in favorites)
        val updated = favorites.filterNot { it == replace }
        if (ref in updated) return copy(favorites = updated)
        require(updated.size < MAX_FAVORITES) { "Remove a favorite first." }
        return copy(favorites = if (replace == null) updated + ref else favorites.map { if (it == replace) ref else it })
    }
    fun unpin(ref: StorageLocationRef) = copy(favorites = favorites.filterNot { it == ref })
    fun visit(ref: StorageLocationRef, now: Long) = copy(recent = (listOf(StorageLocationVisit(ref, now)) + recent.filterNot { it.ref == ref }).take(MAX_RECENT))
    fun forget(ref: StorageLocationRef) = copy(recent = recent.filterNot { it.ref == ref })
    fun clearRecent() = copy(recent = emptyList())
    companion object { const val MAX_FAVORITES = 40; const val MAX_RECENT = 50 }
}

interface StorageLibraryStore {
    fun read(): StorageLibrary
    fun update(transform: (StorageLibrary) -> StorageLibrary): StorageLibrary
}

/** SharedPreferences can change its in-process cache even when a durable commit fails.
 * Fence that store for the remainder of this process instead of accepting uncertain history. */
internal class StorageLibraryWriteFence {
    private var failed = false
    fun checkReadable() = check(!failed) { "Storage library persistence is uncertain; restart the app." }
    fun commit(write: () -> Boolean) {
        checkReadable()
        try {
            check(write()) { "Storage library could not be persisted." }
        } catch (error: Exception) {
            failed = true
            throw error
        }
    }
}

/** Finite diagnostic vocabulary: never export provider IDs, paths, exception messages or credentials. */
enum class LocationStatus(val description: String) {
    ReadyToCheck("Available to check; access is not yet verified"),
    RefreshRequired("Refresh storage observations"),
    VolumeUnavailable("Volume absent, ambiguous or unidentified; reinsert or reselect"),
    LocalUnavailable("Local storage is not currently accessible; refresh or reselect"),
    GrantMissing("Provider permission missing; use the Android picker again"),
    ReadOnly("Write access unavailable; choose another destination"),
    RootUnavailable("Privileged route unavailable; check root settings"),
    RemoteUnavailable("Remote not configured or runtime unavailable"),
    Restricted("Not supported by this operation; choose another location"),
    Unknown("Availability not verified"),
}

data class LocationResolution(val status: LocationStatus, val path: String? = null, val provider: PickerProviderKind? = null) {
    override fun toString() = "LocationResolution(status=$status)"
}

object StorageLibraryPolicy {
    /** Only successful owning-route listings may be remembered. Never preserve a temporary or unidentified mount path. */
    fun folder(path: String, catalog: List<StorageCatalogEntry>): StorageLocationRef? = runCatching {
        val identity = SavedStoragePolicy.persistPath(path, catalog, false)
        val kind = when {
            identity.startsWith(SavedStoragePolicy.VOLUME_PREFIX) -> StorageLocationKind.Volume
            AndroidPathPolicy.storageEndpoint(identity) is StorageEndpoint.Rclone -> StorageLocationKind.Remote
            AndroidPathPolicy.storageEndpoint(identity) is StorageEndpoint.PrivilegedPath -> StorageLocationKind.Privileged
            else -> StorageLocationKind.Local
        }
        StorageLocationRef(kind, identity)
    }.getOrNull()

    fun provider(uri: String, kind: PickerProviderKind, persistedRead: Boolean): StorageLocationRef? = if (!persistedRead) null else runCatching {
        StorageLocationRef(if (kind == PickerProviderKind.Tree) StorageLocationKind.ProviderTree else StorageLocationKind.ProviderDocument, uri)
    }.getOrNull()

    fun resolve(ref: StorageLocationRef, target: FilesystemSelectionTarget, catalog: List<StorageCatalogEntry>, boundary: String?, refreshing: Boolean): LocationResolution {
        fun denied(status: LocationStatus) = LocationResolution(status)
        fun available(path: String, kind: PickerProviderKind? = null) = LocationResolution(LocationStatus.ReadyToCheck, path, kind)
        if (refreshing) return denied(LocationStatus.RefreshRequired)
        if (ref.kind == StorageLocationKind.ProviderTree || ref.kind == StorageLocationKind.ProviderDocument) {
            val kind = if (ref.kind == StorageLocationKind.ProviderTree) PickerProviderKind.Tree else PickerProviderKind.Document
            if (!StoragePickerPolicy.acceptsProvider(target, kind, ref.identity)) return denied(LocationStatus.Restricted)
            val rows = catalog.filter { StoragePickerPolicy.path(it.endpoint) == ref.identity && it.endpoint.route == StorageRoute.Saf }
            val row = rows.singleOrNull() ?: return denied(LocationStatus.GrantMissing)
            if (row.persistedGrant?.read == false || row.capabilities[StorageCapability.Read].state == CapabilityState.Unavailable) return denied(LocationStatus.GrantMissing)
            if (target.destination && (row.persistedGrant?.write == false || row.capabilities[StorageCapability.Write].state == CapabilityState.Unavailable)) return denied(LocationStatus.ReadOnly)
            return available(ref.identity, kind)
        }
        val path = if (ref.kind == StorageLocationKind.Volume) {
            val saved = SavedStoragePolicy.reference(ref.identity, false) ?: return denied(LocationStatus.VolumeUnavailable)
            val read = runCatching { SavedStoragePolicy.resolveVolume(saved, catalog) }.getOrNull() ?: return denied(LocationStatus.VolumeUnavailable)
            if (target.destination && runCatching { SavedStoragePolicy.resolveVolume(saved.copy(destination = true), catalog) }.isFailure) return denied(LocationStatus.ReadOnly)
            read.path
        } else ref.identity
        if (!StoragePickerPolicy.acceptsPath(target, path, boundary)) return denied(LocationStatus.Restricted)
        if (ref.kind == StorageLocationKind.Privileged && catalog.none { it.endpoint is StorageEndpoint.PrivilegedPath && it.capabilities[StorageCapability.List].state != CapabilityState.Unavailable }) return denied(LocationStatus.RootUnavailable)
        if (ref.kind == StorageLocationKind.Local || ref.kind == StorageLocationKind.Privileged) {
            val matches = catalog.filter { entry ->
                val root = when (val endpoint = entry.endpoint) {
                    is StorageEndpoint.NativePath -> endpoint.path.takeIf { ref.kind == StorageLocationKind.Local }
                    is StorageEndpoint.PrivilegedPath -> endpoint.path.takeIf { ref.kind == StorageLocationKind.Privileged }
                    else -> null
                }
                root != null && (StoragePathIdentity.same(path, root) ||
                    StoragePathIdentity.key(path).startsWith(StoragePathIdentity.key(root).trimEnd('/') + "/"))
            }
            // Equivalent roots have equal specificity; conflicting observations fail closed.
            fun specificity(entry: StorageCatalogEntry): Int =
                StoragePickerPolicy.path(entry.endpoint)?.let { StoragePathIdentity.key(it).length } ?: 0
            val longest = matches.maxOfOrNull(::specificity)
            val nearest = matches.filter { specificity(it) == longest }
            if (nearest.size > 1) return denied(LocationStatus.Unknown)
            val match = nearest.singleOrNull()
            if (match?.capabilities?.get(StorageCapability.List)?.state == CapabilityState.Unavailable ||
                match?.capabilities?.get(StorageCapability.Read)?.state == CapabilityState.Unavailable)
                return denied(if (ref.kind == StorageLocationKind.Privileged) LocationStatus.RootUnavailable else LocationStatus.LocalUnavailable)
            if (target.destination && match?.capabilities?.get(StorageCapability.Write)?.state == CapabilityState.Unavailable)
                return denied(LocationStatus.ReadOnly)
        }
        if (ref.kind == StorageLocationKind.Remote) {
            val remote = path.substringAfter("://").substringBefore('/')
            val match = catalog.singleOrNull { (it.endpoint as? StorageEndpoint.Rclone)?.location?.substringAfter("://")?.substringBefore('/') == remote }
            if (match == null || match.capabilities[StorageCapability.List].state == CapabilityState.Unavailable ||
                match.capabilities[StorageCapability.Read].state == CapabilityState.Unavailable) return denied(LocationStatus.RemoteUnavailable)
            if (target.destination && match.capabilities[StorageCapability.Write].state == CapabilityState.Unavailable) return denied(LocationStatus.ReadOnly)
        }
        if (StoragePickerPolicy.selectionIssue(target, path, boundary, catalog) != null) return denied(LocationStatus.Restricted)
        return available(path)
    }

    /** Count-based diagnostics are deliberately not a dump of state or exception text. */
    fun diagnosticExport(library: StorageLibrary, target: FilesystemSelectionTarget, catalog: List<StorageCatalogEntry>, boundary: String?, refreshing: Boolean, operationStates: List<String>): String = buildString {
        appendLine("BKX storage diagnostics v1 (redacted)")
        appendLine("Favorites: ${library.favorites.size}; recent locations: ${library.recent.size}")
        val refs = (library.favorites + library.recent.map { it.ref }).distinct()
        LocationStatus.entries.forEach { status -> appendLine("${status.name}: ${refs.count { resolve(it, target, catalog, boundary, refreshing).status == status }}") }
        StorageCapability.entries.forEach { capability ->
            val counts = catalog.map { it.capabilities[capability].state }
            appendLine("${capability.name}: available=${counts.count { it == CapabilityState.Available }}, unavailable=${counts.count { it == CapabilityState.Unavailable }}, unknown=${counts.count { it == CapabilityState.Unknown }}")
        }
        val allowed = setOf("Queued", "Running", "Success", "Failure", "Cancelled", "Interrupted")
        allowed.sorted().forEach { status -> appendLine("Operation $status: ${operationStates.count { it == status }}") }
    }
}
