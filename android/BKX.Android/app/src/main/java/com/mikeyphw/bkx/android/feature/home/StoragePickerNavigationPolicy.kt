package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.files.StoragePathIdentity

internal data class StorageBreadcrumb(val label: String, val path: String, val internalRoot: Boolean = false,
    val catalogEndpoint: StorageEndpoint? = null, val rootFallbackLabel: Boolean = false)

internal data class StoragePickerNavigation(val breadcrumbs: List<StorageBreadcrumb>) {
    val parent: String? get() = breadcrumbs.getOrNull(breadcrumbs.lastIndex - 1)?.path
}

/** Navigation is a projection of the active picker state, not a new access route.
 * Never decode, canonicalize or guess a route from display labels. */
internal object StoragePickerNavigationPolicy {
    private val internalRoots = StoragePathIdentity.primaryRoots

    fun resolve(state: FilesystemBrowserUiState): StoragePickerNavigation {
        val path = state.currentPath
        if (path.isBlank()) return StoragePickerNavigation(emptyList())
        val current = StorageBreadcrumb(path.trimEnd('/').substringAfterLast('/').ifBlank { path }, path)
        val fallback = StoragePickerNavigation(listOf(current))
        val target = state.target ?: return fallback
        if (!state.open || !StoragePickerPolicy.acceptsPath(target, path, state.boundary)) return fallback
        val remote = state.isRemote
        // A raw percent escape stays raw. Splitting a decoded URI would change the selected object.
        val remoteRoot = if (remote) {
            val authorityEnd = path.indexOf('/', startIndex = "rclone://".length)
            if (authorityEnd < 0) path else path.substring(0, authorityEnd)
        } else null
        val mount = RemovableVolumePolicy.observedSelection(path, state.storageCatalog)
        val observedRoot = when (val endpoint = mount?.endpoint) {
            is StorageEndpoint.RemovableVolume -> endpoint.mountPath
            is StorageEndpoint.NativePath -> endpoint.path
            else -> null
        }
        if (RemovableVolumePolicy.isObservedVolumePath(path) &&
            (state.catalogRefreshing || state.volumeVerificationPending ||
                !RemovableVolumePolicy.usable(mount, destination = false) ||
                (RemovableVolumePolicy.isPrivilegedVolumePath(path) &&
                    (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity == null))) return fallback
        fun under(value: String, root: String): Boolean =
            value.trimEnd('/') == root.trimEnd('/') || value.startsWith(root.trimEnd('/') + "/")
        val internal = internalRoots.firstOrNull { under(path, it) }
        val floor = listOfNotNull(state.boundary, observedRoot, internal, remoteRoot, if (!remote) "/" else null)
            .filter { under(path, it) }.maxByOrNull { it.trimEnd('/').length } ?: return fallback
        val tail = path.trimEnd('/').removePrefix(floor.trimEnd('/')).removePrefix("/")
        if (tail.isNotEmpty() && tail.split('/').any { it.isEmpty() || it == "." || it == ".." }) return fallback
        val rootPath = if (remote && floor == remoteRoot) "$floor/" else floor
        val rootLabel = when {
            floor == internal -> "Internal storage"
            floor == observedRoot -> mount?.label ?: floor
            floor == remoteRoot -> floor.substringAfter("://")
            else -> floor.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
        }
        val catalog = mount.takeIf { floor == observedRoot && floor != internal }
        val rootCrumb = StorageBreadcrumb(rootLabel, rootPath, floor == internal, catalog?.endpoint, catalog?.rootFallbackLabel == true)
        if (tail.isEmpty()) return StoragePickerNavigation(listOf(rootCrumb.copy(path = path)))
        val chain = mutableListOf(rootCrumb)
        var prefix = floor.trimEnd('/')
        for (segment in tail.split('/')) {
            prefix += "/$segment"
            chain.add(StorageBreadcrumb(segment, prefix))
        }
        chain[chain.lastIndex] = chain.last().copy(path = path)
        // Keep only contiguous allowed ancestors. E.g. a managed remote's scope cannot be
        // left by clicking a breadcrumb even when the view model would reject that event.
        val eligible = chain.asReversed().takeWhile { crumb ->
            StoragePickerPolicy.acceptsPath(target, crumb.path, state.boundary)
        }.asReversed()
        return StoragePickerNavigation(eligible.ifEmpty { listOf(current) })
    }
}
