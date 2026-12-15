package com.mikeyphw.bkx.android.core.files

/** A request-local list of successfully browsed folder identities, never cached authorization. */
data class StorageHistoryRequest(val requestId: String, val index: Int, val ref: StorageLocationRef)

data class StorageNavigationHistory(val entries: List<StorageLocationRef> = emptyList(), val cursor: Int = -1) {
    init {
        require(entries.size <= LIMIT && (if (entries.isEmpty()) cursor == -1 else cursor in entries.indices))
        require(entries.all { it.kind in FOLDER_KINDS })
    }

    fun record(ref: StorageLocationRef?): StorageNavigationHistory {
        if (StoragePathIdentity.sameReference(ref, entries.getOrNull(cursor))) return this
        // A successful new route branches from the last confirmed location; failed requests do not call this.
        val retained = entries.take(cursor + 1)
        val next = (retained + listOfNotNull(ref)).takeLast(LIMIT)
        return StorageNavigationHistory(next, next.lastIndex)
    }

    fun arrived(request: StorageHistoryRequest, actual: StorageLocationRef?): StorageNavigationHistory {
        require(entries.getOrNull(request.index) == request.ref && StoragePathIdentity.sameReference(actual, request.ref))
        return copy(cursor = request.index)
    }

    fun request(state: FilesystemBrowserUiState, index: Int): StorageHistoryRequest? =
        entries.getOrNull(index)?.takeIf { state.open && state.requestId.isNotBlank() && !state.catalogRefreshing &&
            !state.volumeVerificationPending && !state.basketVerificationPending }
            ?.let { StorageHistoryRequest(state.requestId, index, it) }

    private fun atCursor(state: FilesystemBrowserUiState): Boolean =
        entries.getOrNull(cursor)?.let { StoragePathIdentity.sameReference(it, reference(state, state.currentPath)) } == true

    fun back(state: FilesystemBrowserUiState): StorageHistoryRequest? = request(state, if (atCursor(state)) cursor - 1 else cursor)
    fun forward(state: FilesystemBrowserUiState): StorageHistoryRequest? = if (atCursor(state)) request(state, cursor + 1) else null

    fun admits(state: FilesystemBrowserUiState, request: StorageHistoryRequest): Boolean =
        this.request(state, request.index) == request

    companion object {
        const val LIMIT = 32
        private val FOLDER_KINDS = setOf(StorageLocationKind.Local, StorageLocationKind.Privileged, StorageLocationKind.Volume, StorageLocationKind.Remote)

        fun reference(state: FilesystemBrowserUiState, path: String): StorageLocationRef? {
            val target = state.target ?: return null
            if (!state.open || !StoragePickerPolicy.acceptsPath(target, path, state.boundary) ||
                (RemovableVolumePolicy.isObservedVolumePath(path) && (state.catalogRefreshing || state.volumeVerificationPending))) return null
            return StorageLibraryPolicy.folder(path, state.storageLibraryCatalog)?.takeIf { it.kind in FOLDER_KINDS }
        }

        /** Browse the managed root even though it is not a valid final destination. Other routes
         * retain the existing saved-reference policy, including UUID and capability checks. */
        fun resolve(ref: StorageLocationRef, target: FilesystemSelectionTarget, catalog: List<StorageCatalogEntry>, boundary: String?): LocationResolution {
            if (ref.kind !in FOLDER_KINDS) return LocationResolution(LocationStatus.Restricted)
            if (target == FilesystemSelectionTarget.RepositoryManagedDrive && ref.kind == StorageLocationKind.Remote &&
                boundary != null && ref.identity.trimEnd('/') == boundary.trimEnd('/') &&
                StoragePickerPolicy.acceptsPath(target, ref.identity, boundary)) {
                val rows = catalog.filter { (it.endpoint as? StorageEndpoint.Rclone)?.location?.substringAfter("://")?.substringBefore('/') ==
                    ref.identity.substringAfter("://").substringBefore('/') }
                val row = rows.singleOrNull() ?: return LocationResolution(LocationStatus.RemoteUnavailable)
                if (row.capabilities[StorageCapability.List].state == CapabilityState.Unavailable ||
                    row.capabilities[StorageCapability.Read].state == CapabilityState.Unavailable) return LocationResolution(LocationStatus.RemoteUnavailable)
                return LocationResolution(LocationStatus.ReadyToCheck, ref.identity)
            }
            return StorageLibraryPolicy.resolve(ref, target, catalog, boundary, false)
        }
    }
}
