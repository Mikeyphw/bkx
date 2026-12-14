package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_REMOTE_NAME
import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI

/** Operation-specific policy for the shared storage picker. A selection is not authorization. */
enum class FilesystemSelectionTarget(
    val folderOnly: Boolean,
    val allowCurrentFolder: Boolean,
    val allowRemote: Boolean = false,
    val destination: Boolean = false,
    val providerKind: PickerProviderKind? = null,
    val editor: Boolean = false,
    val remoteOnly: Boolean = false,
) {
    BackupSource(false, true, providerKind = PickerProviderKind.Tree),
    BackupDestination(true, true, allowRemote = true, destination = true),
    BackupArchiveDestination(true, true, allowRemote = true, destination = true, providerKind = PickerProviderKind.Tree),
    Archive(false, false, allowRemote = true, providerKind = PickerProviderKind.Document),
    ChrootImportArchive(false, false, allowRemote = true),
    RestoreDestination(true, true, destination = true),
    SnapshotRestoreDestination(true, true, destination = true),
    TransferSource(false, true, allowRemote = true, providerKind = PickerProviderKind.Tree),
    TransferDestination(true, true, allowRemote = true, destination = true),
    TransferPushSource(false, true, providerKind = PickerProviderKind.Tree),
    TransferPullDestination(true, true, destination = true),
    RepositoryLocal(true, true, destination = true, editor = true),
    RepositoryRemote(true, true, allowRemote = true, destination = true, editor = true, remoteOnly = true),
    RepositoryManagedDrive(true, true, allowRemote = true, destination = true, editor = true, remoteOnly = true),
    SavedJobSource(false, true, editor = true),
    SavedArchiveSource(false, true, providerKind = PickerProviderKind.Tree, editor = true),
    SavedArchiveDestination(true, true, allowRemote = true, destination = true, providerKind = PickerProviderKind.Tree, editor = true),
    SavedTransferSource(false, true, allowRemote = true, editor = true),
    SavedTransferSyncSource(true, true, allowRemote = true, editor = true),
    SavedJobDestination(true, true, allowRemote = true, destination = true, editor = true),
    SavedLocalDestination(true, true, destination = true, editor = true),
}

enum class PickerProviderKind { Document, Tree }
enum class FilesystemEntryKind { Directory, File, Symlink, Special, Unreadable }

data class FilesystemBrowserEntry(
    val path: String,
    val name: String,
    val kind: FilesystemEntryKind,
    val sizeBytes: Long? = null,
    val modifiedAtEpochMillis: Long? = null,
) {
    val selectable: Boolean get() = kind == FilesystemEntryKind.Directory || kind == FilesystemEntryKind.File
}

/** An editor result belongs only to the editor instance that opened it. Never persisted as a grant. */
data class EditorStorageSelection(val ownerKey: String, val target: FilesystemSelectionTarget, val path: String)

data class StoragePickerChoice(val label: String, val endpoint: StorageEndpoint, val path: String, val unavailableReason: String?, val destination: Boolean = false) {
    val enabled: Boolean get() = unavailableReason == null
    val routeLabel: String get() = if (destination && endpoint is StorageEndpoint.SafTree) "Android SAF · staged publication" else StoragePickerPolicy.routeLabel(endpoint)
}

object StoragePickerPolicy {
    // Saved jobs already support a list of paths. A filename containing a comma must remain one item.
    fun savedPaths(value: String): List<String> = value.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().toList()
    fun appendSavedSource(value: String, path: String, single: Boolean): String =
        (if (single) listOf(path) else (savedPaths(value) + path).distinct()).joinToString("\n")

    fun routeLabel(endpoint: StorageEndpoint): String = when (endpoint.route) {
        StorageRoute.Native -> if (endpoint is StorageEndpoint.RemovableVolume) "Native USB / SD filesystem" else "Native filesystem"
        StorageRoute.Root -> "Root route required"
        StorageRoute.Saf -> "Android SAF · staged read"
        StorageRoute.Rclone -> "Remote · Rclone"
        StorageRoute.Skybind -> "Skybind · metadata only"
    }

    fun path(endpoint: StorageEndpoint): String? = when (endpoint) {
        is StorageEndpoint.NativePath -> endpoint.path
        is StorageEndpoint.PrivilegedPath -> endpoint.path
        is StorageEndpoint.RemovableVolume -> endpoint.mountPath
        is StorageEndpoint.Rclone -> endpoint.location
        is StorageEndpoint.SafDocument -> endpoint.uri
        is StorageEndpoint.SafTree -> endpoint.uri
        is StorageEndpoint.Skybind -> null
    }

    private fun atOrUnder(path: String, root: String): Boolean =
        path.trimEnd('/') == root.trimEnd('/') || path.startsWith(root.trimEnd('/') + "/")

    fun acceptsPath(target: FilesystemSelectionTarget, path: String, boundary: String? = null): Boolean {
        if (path != path.trim() || path.any { it.isISOControl() || it == '\\' } || path.split('/').any { it == ".." }) return false
        if (target == FilesystemSelectionTarget.RepositoryManagedDrive && boundary != BKX_GOOGLE_DRIVE_ROOT_URI) return false
        val endpoint = AndroidPathPolicy.storageEndpoint(path) ?: return false
        if (endpoint is StorageEndpoint.Rclone) {
            if (!target.allowRemote) return false
            // The decoded remote path must not contain traversal or encoded separators that escape a scoped root.
            val uri = runCatching { java.net.URI(path.replace(" ", "%20")) }.getOrNull() ?: return false
            val decoded = uri.path.orEmpty()
            if (decoded.split('/').any { it == ".." || it == "." } || decoded.any { it.isISOControl() || it == '\\' }) return false
            val managed = uri.rawAuthority.equals(BKX_GOOGLE_DRIVE_REMOTE_NAME, ignoreCase = true)
            val scope = if (managed) BKX_GOOGLE_DRIVE_ROOT_URI else boundary
            if (target == FilesystemSelectionTarget.RepositoryRemote && managed) return false
            if (boundary != null && !atOrUnder(path, boundary)) return false
            if (scope != null && (!atOrUnder(path, scope) || Regex("%2f", RegexOption.IGNORE_CASE).containsMatchIn(path))) return false
        } else if (target.remoteOnly || boundary != null) return false
        return true
    }

    fun providerKinds(target: FilesystemSelectionTarget): List<PickerProviderKind> =
        if (target in setOf(FilesystemSelectionTarget.BackupSource, FilesystemSelectionTarget.SavedArchiveSource)) listOf(PickerProviderKind.Document, PickerProviderKind.Tree)
        else listOfNotNull(target.providerKind)

    fun acceptsProvider(target: FilesystemSelectionTarget, kind: PickerProviderKind, uri: String): Boolean =
        kind in providerKinds(target) && runCatching {
            ProviderReadSelection(uri, if (kind == PickerProviderKind.Tree) UserSelectionKind.Tree else UserSelectionKind.Document)
        }.isSuccess

    fun catalogChoices(target: FilesystemSelectionTarget, catalog: List<StorageCatalogEntry>, boundary: String?): List<StoragePickerChoice> =
        catalog.mapNotNull { entry ->
            val endpoint = entry.endpoint
            val path = path(endpoint) ?: return@mapNotNull null
            val provider = when (endpoint) {
                is StorageEndpoint.SafDocument -> PickerProviderKind.Document
                is StorageEndpoint.SafTree -> PickerProviderKind.Tree
                else -> null
            }
            if (provider != null) {
                if (!acceptsProvider(target, provider, path)) return@mapNotNull null
            } else if (!acceptsPath(target, path, boundary)) return@mapNotNull null
            val required = if (provider == null) StorageCapability.List else if (target.destination) StorageCapability.Write else StorageCapability.Read
            val assessment = entry.capabilities[required]
            val reason = assessment.takeIf { it.state == CapabilityState.Unavailable }?.reason
                ?: if (target.destination && endpoint is StorageEndpoint.RemovableVolume) entry.capabilities[StorageCapability.Write]
                    .takeIf { it.state == CapabilityState.Unavailable }?.reason else null
            val label = if (target.destination && endpoint is StorageEndpoint.RemovableVolume && reason == null) {
                val limit = entry.capabilities.maxFileBytes
                if (limit == null) "${entry.label} · file limit unknown" else "${entry.label} · max $limit bytes/file"
            } else entry.label
            StoragePickerChoice(label, endpoint, path, reason, target.destination)
        }.distinctBy { it.endpoint }

    fun selectionIssue(target: FilesystemSelectionTarget, path: String, boundary: String?, catalog: List<StorageCatalogEntry>): String? {
        if (!acceptsPath(target, path, boundary)) return "This location is not supported by the current selection."
        if (target == FilesystemSelectionTarget.RepositoryManagedDrive) {
            if (boundary == null || path.trimEnd('/') == boundary.trimEnd('/')) return "Choose a folder below the managed Drive root."
            if (path.removePrefix("$boundary/").contains("..")) return "The repository child path is not supported."
        }
        val mount = RemovableVolumePolicy.observedSelection(path, catalog)
        if (RemovableVolumePolicy.isObservedVolumePath(path) && mount == null) return "Choose a currently discovered storage volume."
        if (RemovableVolumePolicy.isPrivilegedVolumePath(path) && (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity == null) return "Choose a currently discovered privileged mount."
        mount?.capabilities?.get(StorageCapability.List)?.takeIf { it.state == CapabilityState.Unavailable }?.let { return it.reason }
        if (target.destination && path.startsWith('/')) {
            AndroidPathPolicy.restrictedWriteReason(path)?.let { return it }
            mount?.capabilities?.get(StorageCapability.Write)?.takeIf { it.state == CapabilityState.Unavailable }?.let { return it.reason }
        }
        return null
    }
}

data class FilesystemBrowserUiState(
    val open: Boolean = false,
    val target: FilesystemSelectionTarget? = null,
    val currentPath: String = "/storage/emulated/0",
    val entries: List<FilesystemBrowserEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val showHidden: Boolean = true,
    val folderOnlyOverride: Boolean? = null,
    val listedPath: String? = null,
    val storageCatalog: List<StorageCatalogEntry> = emptyList(),
    // Current discovery only: disconnected historical mount rows must never be durable UUID candidates.
    val storageLibraryCatalog: List<StorageCatalogEntry> = emptyList(),
    val requestId: String = "",
    val editorKey: String? = null,
    val boundary: String? = null,
    val nextOffset: Int? = null,
    val catalogRefreshing: Boolean = false,
    val volumeVerificationPending: Boolean = false,
) {
    val currentVolume: StorageCatalogEntry? get() = RemovableVolumePolicy.containingMount(currentPath, storageCatalog)
    val storageEndpoint: StorageEndpoint? get() = currentVolume?.endpoint?.takeIf {
        it is StorageEndpoint.RemovableVolume && it.mountPath == AndroidPathPolicy.canonicalize(currentPath)
    } ?: AndroidPathPolicy.storageEndpoint(currentPath)
    val storageCapabilities: StorageCapabilityReport? get() = storageEndpoint?.let { endpoint ->
        StorageCapabilityReport(endpoint, if (listingCurrent) mapOf(
            StorageCapability.List to CapabilityAssessment(CapabilityState.Available, "Current directory listing completed."),
        ) else emptyMap())
    }
    val isRemote: Boolean get() = currentPath.startsWith("rclone://", ignoreCase = true)
    val folderOnly: Boolean get() = folderOnlyOverride ?: target?.folderOnly ?: false
    val listingCurrent: Boolean get() = open && !loading && error == null && listedPath == currentPath
    val choices: List<StoragePickerChoice> get() = target?.let { StoragePickerPolicy.catalogChoices(it, storageCatalog, boundary) }.orEmpty()
    val selectionIssue: String? get() = target?.let { StoragePickerPolicy.selectionIssue(it, currentPath, boundary, storageCatalog) }
    val canUseCurrentFolder: Boolean get() = listingCurrent && target?.allowCurrentFolder == true && selectionIssue == null && !volumeVerificationPending &&
        (!RemovableVolumePolicy.isObservedVolumePath(currentPath) || !catalogRefreshing)

    fun canSelect(path: String, isDirectory: Boolean): Boolean {
        val selectedTarget = target ?: return false
        if (!listingCurrent || volumeVerificationPending || (catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(path)) || (folderOnly && !isDirectory) || (isDirectory && !selectedTarget.allowCurrentFolder)) return false
        if (StoragePickerPolicy.selectionIssue(selectedTarget, path, boundary, storageCatalog) != null) return false
        return if (isDirectory) path == currentPath && canUseCurrentFolder else entries.any {
            it.path == path && it.selectable && (it.kind == FilesystemEntryKind.Directory) == isDirectory
        }
    }
}
