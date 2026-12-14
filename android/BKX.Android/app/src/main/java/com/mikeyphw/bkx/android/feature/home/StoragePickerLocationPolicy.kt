package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.CapabilityState
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.PickerProviderKind
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.files.StorageCapability
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StoragePickerChoice

internal enum class StorageLocationSection(val title: String) {
    Device("On this device"), Remote("Remote locations"), Granted("Granted Android locations"),
    Advanced("Advanced · privileged storage"), Unavailable("Unavailable for this selection"),
}

internal enum class StorageLocationPage(val title: String) {
    Main("Storage locations"), Saved("Favorites / recent"), External("Open with another app"), Diagnostics("Storage diagnostics"),
}

internal data class StorageLocationItem(
    val choice: StoragePickerChoice,
    val section: StorageLocationSection,
    val label: String,
    val provider: PickerProviderKind?,
    val enabled: Boolean,
    val current: Boolean,
    val details: List<String>,
)

/** Pure presentation projection of the existing operation-specific catalog. Never creates an
 * endpoint, resolves a provider URI to a path, or grants access. */
internal object StoragePickerLocationPolicy {
    fun items(state: FilesystemBrowserUiState, providerAvailable: Boolean): List<StorageLocationItem> {
        val choices = state.choices
        fun provider(choice: StoragePickerChoice): PickerProviderKind? = when (choice.endpoint) {
            is StorageEndpoint.SafTree -> PickerProviderKind.Tree
            is StorageEndpoint.SafDocument -> PickerProviderKind.Document
            else -> null
        }
        fun enabled(choice: StoragePickerChoice): Boolean = choice.enabled &&
            (provider(choice) == null || providerAvailable) &&
            (!(state.catalogRefreshing || state.volumeVerificationPending) || choice.endpoint !is StorageEndpoint.RemovableVolume)
        // Raw remote escapes and provider identities are never decoded. A path-prefix match
        // must end on a segment boundary, and competing equal roots do not get a checkmark.
        fun contains(choice: StoragePickerChoice): Boolean {
            if (provider(choice) != null || !enabled(choice)) return false
            if (choice.endpoint is StorageEndpoint.RemovableVolume && state.volumeVerificationPending) return false
            val root = choice.path.trimEnd('/')
            return state.currentPath.trimEnd('/') == root || state.currentPath.startsWith("$root/")
        }
        val observedMount = RemovableVolumePolicy.isObservedVolumePath(state.currentPath)
        val mount = if (observedMount) RemovableVolumePolicy.observedSelection(state.currentPath, state.storageCatalog) else null
        val mountConfirmed = !observedMount || (!state.volumeVerificationPending &&
            RemovableVolumePolicy.usable(mount, state.target?.destination == true) &&
            (!RemovableVolumePolicy.isPrivilegedVolumePath(state.currentPath) ||
                (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity != null))
        val allowedPath = state.target?.let { StoragePickerPolicy.acceptsPath(it, state.currentPath, state.boundary) } == true
        val candidates = if (state.listingCurrent && !state.catalogRefreshing && allowedPath && mountConfirmed) {
            choices.filter { contains(it) && (!observedMount || it.endpoint == mount?.endpoint) }
        } else emptyList()
        val longest = candidates.maxOfOrNull { it.path.trimEnd('/').length }
        val current = candidates.filter { it.path.trimEnd('/').length == longest }.singleOrNull()
        return choices.map { choice ->
            val endpoint = choice.endpoint
            val kind = provider(choice)
            val section = when (endpoint) {
                is StorageEndpoint.RemovableVolume -> when {
                    !choice.enabled -> StorageLocationSection.Unavailable
                    endpoint.privileged -> StorageLocationSection.Advanced
                    else -> StorageLocationSection.Device
                }
                is StorageEndpoint.PrivilegedPath -> StorageLocationSection.Advanced
                is StorageEndpoint.NativePath -> StorageLocationSection.Device
                is StorageEndpoint.Rclone -> StorageLocationSection.Remote
                else -> StorageLocationSection.Granted
            }
            val observed = state.storageCatalog.singleOrNull { it.endpoint == endpoint }
            val fresh = !state.catalogRefreshing && !(endpoint is StorageEndpoint.RemovableVolume && state.volumeVerificationPending)
            val report = observed?.capabilities?.takeIf { fresh && choice.enabled }
            val details = buildList {
                if (kind == null) add(choice.path)
                add(when {
                    !fresh && endpoint is StorageEndpoint.RemovableVolume -> "Checking storage observations"
                    endpoint is StorageEndpoint.PrivilegedPath || endpoint is StorageEndpoint.RemovableVolume && endpoint.privileged -> "Root access required"
                    kind != null -> choice.routeLabel
                    endpoint is StorageEndpoint.Rclone -> "Remote storage"
                    else -> "Access checked when opened"
                })
                choice.unavailableReason?.let { add(it) }
                if (choice.enabled && report?.get(StorageCapability.Write)?.state == CapabilityState.Unavailable) add("Write access unavailable")
                report?.freeBytes?.let { bytes ->
                    val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
                    var value = bytes.toDouble()
                    var index = 0
                    while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
                    val amount = if (index == 0) "$bytes B" else String.format(java.util.Locale.ROOT, "%.1f %s", value, units[index])
                    add("Observed free space: $amount")
                }
                if (choice.destination && endpoint is StorageEndpoint.RemovableVolume && choice.enabled) {
                    add(report?.maxFileBytes?.let { "Maximum file: $it bytes" } ?: "File size limit unknown")
                }
            }
            StorageLocationItem(choice, section, observed?.label ?: choice.label, kind, enabled(choice), choice == current, details)
        }
    }
}
