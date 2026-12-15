package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

internal enum class StorageAccessStatus(val label: String, val caution: Boolean = false) {
    NotVerified("Access not yet verified"), Checking("Checking access"),
    ObservedListing("Folder listed"), RetentionPossible("Persistent access possible"),
    RetentionRequired("Persistent access required"), RetainedRead("Retained read permission observed"),
    RetainedReadWrite("Retained read/write permission observed"),
    Temporary("Temporary access only", true), GrantMissing("Required permission not observed", true),
    Unavailable("Access unavailable", true), ReadOnly("Write access unavailable", true),
    RootRequired("Root access required", true),
}

internal data class StorageAccessPresentation(
    val route: String,
    val status: StorageAccessStatus,
    val detail: String,
    val detailParts: List<String> = listOf(detail),
) {
    val summary: String get() = "$route · ${status.label}"
    val lines: List<String> get() = listOf(summary, detail)
}

/** Presentation only. Never grants or validates access; actual launch and I/O retain ownership.
 * Persisted permission observations and successful listings are independent kinds of evidence. */
internal object StorageAccessPolicy {
    private fun providerRoute(target: FilesystemSelectionTarget, kind: PickerProviderKind): String = when {
        target.destination -> "Android provider · staged publication"
        target.editor -> "Android provider · saved reference"
        kind == PickerProviderKind.Tree -> "Android provider · staged read"
        target == FilesystemSelectionTarget.BackupSource || target == FilesystemSelectionTarget.Archive ->
            "Android provider · streaming or staging"
        else -> "Android provider · staged read"
    }

    private fun providerDetail(target: FilesystemSelectionTarget, kind: PickerProviderKind): String = when {
        target.destination -> if (target.editor) "Retains a folder reference; the archive is staged and published when the job runs. Provider writes are checked at publication."
            else "The archive is staged locally before publication. Provider writes are checked at publication."
        target.editor -> "Retains a provider reference for a saved job; access is rechecked when it runs."
        kind == PickerProviderKind.Tree -> "Folder contents are copied into controlled local staging."
        target == FilesystemSelectionTarget.BackupSource || target == FilesystemSelectionTarget.Archive ->
            "Eligible documents may stream directly; otherwise BKX stages a local copy. The route is decided after selection."
        else -> "Content is copied into controlled local staging."
    }

    fun picker(target: FilesystemSelectionTarget, action: ExternalPickerAction): StorageAccessPresentation {
        val kind = action.kind
        val (status, permission) = when {
            action.transientOnly -> StorageAccessStatus.Temporary to "This action cannot retain a new grant; select again if access expires."
            target.destination -> StorageAccessStatus.RetentionRequired to "Requires retained read/write folder permission."
            target.editor -> StorageAccessStatus.RetentionRequired to "Requires retained read permission."
            else -> StorageAccessStatus.RetentionPossible to "Reusable only if Android grants and BKX retains permission."
        }
        return StorageAccessPresentation(providerRoute(target, kind), status, "$permission ${providerDetail(target, kind)}", listOf(permission, providerDetail(target, kind)))
    }

    private fun provider(target: FilesystemSelectionTarget, kind: PickerProviderKind, report: StorageCatalogEntry?,
                         fresh: Boolean, blocked: Boolean): StorageAccessPresentation {
        val bits = report?.persistedGrant
        val status = when {
            !fresh -> StorageAccessStatus.Checking
            bits != null && (!bits.read || target.destination && !bits.write) -> StorageAccessStatus.GrantMissing
            blocked -> StorageAccessStatus.Unavailable
            bits == null -> StorageAccessStatus.NotVerified
            bits.read && bits.write -> StorageAccessStatus.RetainedReadWrite
            else -> StorageAccessStatus.RetainedRead
        }
        val detail = when (status) {
            StorageAccessStatus.Checking -> "Wait for current permission observations."
            StorageAccessStatus.GrantMissing -> "Pick the file or folder again with the required permission."
            StorageAccessStatus.Unavailable -> "This selection is currently unavailable."
            StorageAccessStatus.NotVerified -> "No unambiguous retained grant observation. Access must be checked."
            else -> "Permission was observed, not successful provider access. ${providerDetail(target, kind)}"
        }
        return StorageAccessPresentation(providerRoute(target, kind), status, detail,
            if (status in setOf(StorageAccessStatus.RetainedRead, StorageAccessStatus.RetainedReadWrite))
                listOf("Permission was observed, not successful provider access.", providerDetail(target, kind)) else listOf(detail))
    }

    private fun pathRoute(endpoint: StorageEndpoint): String = when (endpoint.route) {
        StorageRoute.Native -> if (endpoint is StorageEndpoint.RemovableVolume) "Device storage · USB / SD" else "Device filesystem"
        StorageRoute.Root -> "Privileged filesystem"
        StorageRoute.Rclone -> "Remote storage · Rclone"
        StorageRoute.Skybind -> "Remote metadata only"
        StorageRoute.Saf -> "Android provider"
    }

    private fun path(endpoint: StorageEndpoint, report: StorageCatalogEntry?, fresh: Boolean, blocked: Boolean,
                     listed: Boolean): StorageAccessPresentation {
        val capabilities = report?.capabilities
        val status = when {
            !fresh -> StorageAccessStatus.Checking
            blocked || capabilities?.get(StorageCapability.List)?.state == CapabilityState.Unavailable -> StorageAccessStatus.Unavailable
            capabilities?.get(StorageCapability.Write)?.state == CapabilityState.Unavailable -> StorageAccessStatus.ReadOnly
            endpoint.route == StorageRoute.Root -> StorageAccessStatus.RootRequired
            listed -> StorageAccessStatus.ObservedListing
            else -> StorageAccessStatus.NotVerified
        }
        val detail = when (status) {
            StorageAccessStatus.Checking -> "Wait for current storage observations."
            StorageAccessStatus.Unavailable -> "Reopen or refresh the location before selecting it."
            StorageAccessStatus.ReadOnly -> "Browsing does not establish write access. Choose a writable destination."
            StorageAccessStatus.RootRequired -> "Privileged access is checked when used; a listing does not prove write access."
            StorageAccessStatus.ObservedListing -> "This folder was listed. File access and any required writes are checked separately."
            else -> "Access is checked when opened; the route is not a permission grant."
        }
        val routeDetail = if (endpoint.route == StorageRoute.Native && status in setOf(StorageAccessStatus.NotVerified, StorageAccessStatus.ObservedListing))
            "$detail Root fallback may be used if configured." else detail
        return StorageAccessPresentation(pathRoute(endpoint), status, routeDetail,
            if (routeDetail == detail) listOf(detail) else listOf(detail, "Root fallback may be used if configured."))
    }

    fun catalog(state: FilesystemBrowserUiState, choice: StoragePickerChoice): StorageAccessPresentation? {
        val target = state.target ?: return null
        val endpoint = choice.endpoint
        val report = state.storageCatalog.singleOrNull { it.endpoint == endpoint }
        val fresh = !state.catalogRefreshing && !(endpoint is StorageEndpoint.RemovableVolume && state.volumeVerificationPending)
        return when (endpoint) {
            is StorageEndpoint.SafTree -> provider(target, PickerProviderKind.Tree, report, fresh, !choice.enabled)
            is StorageEndpoint.SafDocument -> provider(target, PickerProviderKind.Document, report, fresh, !choice.enabled)
            else -> path(endpoint, report, fresh, !choice.enabled, false)
        }
    }

    fun current(state: FilesystemBrowserUiState): StorageAccessPresentation? {
        val target = state.target ?: return null
        if (!state.open || !StoragePickerPolicy.acceptsPath(target, state.currentPath, state.boundary)) return null
        val observedVolume = RemovableVolumePolicy.isObservedVolumePath(state.currentPath)
        val mount = if (observedVolume) RemovableVolumePolicy.observedSelection(state.currentPath, state.storageCatalog) else null
        if (observedVolume && (state.catalogRefreshing || state.volumeVerificationPending))
            return StorageAccessPresentation("Removable storage", StorageAccessStatus.Checking, "Wait for current volume identity and access observations.")
        if (observedVolume && (!RemovableVolumePolicy.usable(mount, destination = false) ||
                RemovableVolumePolicy.isPrivilegedVolumePath(state.currentPath) && (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity == null))
            return StorageAccessPresentation("Removable storage", StorageAccessStatus.Unavailable, "Reopen a currently discovered volume.")
        val endpoint = mount?.endpoint ?: state.storageEndpoint ?: return null
        // Only exact current endpoint or unambiguous mounted-root observations, never an arbitrary ancestor's permission.
        val report = mount ?: state.storageCatalog.singleOrNull { it.endpoint == endpoint }
        val blocked = state.error != null || target.destination && state.selectionIssue != null
        return path(endpoint, report, !state.catalogRefreshing && !state.loading && !state.volumeVerificationPending,
            blocked, state.listingCurrent)
    }

    fun saved(state: FilesystemBrowserUiState, ref: StorageLocationRef, resolution: LocationResolution): StorageAccessPresentation? {
        val target = state.target ?: return null
        val kind = when (ref.kind) {
            StorageLocationKind.ProviderTree -> PickerProviderKind.Tree
            StorageLocationKind.ProviderDocument -> PickerProviderKind.Document
            else -> {
                val route = when (ref.kind) {
                    StorageLocationKind.Local -> "Device filesystem"
                    StorageLocationKind.Privileged -> "Privileged filesystem"
                    StorageLocationKind.Volume -> "Removable storage"
                    StorageLocationKind.Remote -> "Remote storage · Rclone"
                    else -> return null
                }
                val status = when (resolution.status) {
                    LocationStatus.RefreshRequired -> StorageAccessStatus.Checking
                    LocationStatus.ReadOnly -> StorageAccessStatus.ReadOnly
                    LocationStatus.ReadyToCheck -> if (ref.kind == StorageLocationKind.Privileged) StorageAccessStatus.RootRequired else StorageAccessStatus.NotVerified
                    LocationStatus.Unknown -> StorageAccessStatus.NotVerified
                    else -> StorageAccessStatus.Unavailable
                }
                return StorageAccessPresentation(route, status, resolution.status.description)
            }
        }
        val report = state.storageLibraryCatalog.singleOrNull { StoragePickerPolicy.path(it.endpoint) == ref.identity && it.endpoint.route == StorageRoute.Saf }
        if (state.catalogRefreshing || resolution.status == LocationStatus.RefreshRequired) return provider(target, kind, null, false, false)
        if (resolution.status == LocationStatus.GrantMissing || resolution.status == LocationStatus.ReadOnly)
            return StorageAccessPresentation(providerRoute(target, kind), StorageAccessStatus.GrantMissing, "Required permission is absent from current observations. Pick the file or folder again.")
        return provider(target, kind, report, true, resolution.status != LocationStatus.ReadyToCheck)
    }
}
