package com.mikeyphw.bkx.android.core.files

/** Recovery is a bookmark operation, never an authorization to run a saved job. */
object StorageReferenceRecovery {
    fun contains(library: StorageLibrary, ref: StorageLocationRef): Boolean =
        ref in library.favorites || library.recent.any { it.ref == ref }

    fun providerKind(ref: StorageLocationRef): PickerProviderKind? = when (ref.kind) {
        StorageLocationKind.ProviderTree -> PickerProviderKind.Tree
        StorageLocationKind.ProviderDocument -> PickerProviderKind.Document
        else -> null
    }

    fun canReauthorize(ref: StorageLocationRef, target: FilesystemSelectionTarget, status: LocationStatus): Boolean =
        status in setOf(LocationStatus.GrantMissing, LocationStatus.ReadOnly) &&
            providerKind(ref)?.let { StoragePickerPolicy.acceptsProvider(target, it, ref.identity) } == true

    fun guidance(status: LocationStatus): String? = when (status) {
        LocationStatus.GrantMissing -> "Reauthorize the same Android location, or explicitly choose a replacement."
        LocationStatus.VolumeUnavailable -> "Reconnect the original volume and check again. A different device at the old mount path is not a match."
        LocationStatus.LocalUnavailable -> "Check access or browse to a replacement folder."
        LocationStatus.ReadOnly -> "Restore write access or choose another destination."
        LocationStatus.RootUnavailable -> "Check root availability, then check again."
        LocationStatus.RemoteUnavailable -> "Check the remote configuration and runtime, then check again."
        LocationStatus.Restricted -> "Use a compatible picker or replace the favorite with an allowed location."
        LocationStatus.Unknown -> "Check current storage observations before using this location."
        LocationStatus.RefreshRequired, LocationStatus.ReadyToCheck -> null
    }

    /** Android result must be one exact URI and kind, for the still-current saved reference.
     * Even a sibling under the same tree must not silently retarget a bookmark. */
    fun requireReauthorization(library: StorageLibrary, ref: StorageLocationRef, target: FilesystemSelectionTarget,
        selected: List<String>, kind: PickerProviderKind, read: Boolean, write: Boolean, persistable: Boolean) {
        require(contains(library, ref)) { "Saved location was removed." }
        require(providerKind(ref) == kind && StoragePickerPolicy.acceptsProvider(target, kind, ref.identity)) { "Location is not supported by this picker." }
        require(selected == listOf(ref.identity)) { "Choose the exact saved location. To change its identity, replace the favorite explicitly." }
        require(read && persistable && (!target.destination || write)) { "Android did not grant the required persistent access." }
    }

    /** Compare-and-replace under the library store lock; never recreate a removed favorite. */
    fun replace(library: StorageLibrary, previous: StorageLocationRef, candidate: StorageLocationRef): StorageLibrary {
        require(previous in library.favorites) { "Favorite changed or was removed." }
        require(previous != candidate) { "Choose a different location, or reauthorize the existing reference." }
        return library.pin(candidate, previous)
    }
}
