package com.mikeyphw.bkx.android.storage

import com.mikeyphw.bkx.android.core.files.LocalStorageObservation
import com.mikeyphw.bkx.android.core.files.RemovableMountObservation
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.VolumeMountState
import com.mikeyphw.bkx.android.core.files.VolumeObservationSource
import com.mikeyphw.bkx.android.core.files.StorageCapabilityDiscovery
import com.mikeyphw.bkx.android.core.files.PersistedGrantObservation
import com.mikeyphw.bkx.android.core.files.StorageCatalogEntry
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.remotes.RcloneConfigSnapshot
import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.core.net.toUri
import java.io.File

sealed interface AllFilesAccessState {
    data object Granted : AllFilesAccessState
    data object NeedsGrant : AllFilesAccessState
    data object LegacyPlatform : AllFilesAccessState
}

class AndroidStorageAccessManager(
    context: Context,
) {
    private val appContext = context.applicationContext ?: context

    fun hasAllFilesAccess(): Boolean = state() != AllFilesAccessState.NeedsGrant

    fun state(): AllFilesAccessState = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> AllFilesAccessState.LegacyPlatform
        Environment.isExternalStorageManager() -> AllFilesAccessState.Granted
        else -> AllFilesAccessState.NeedsGrant
    }

    /**
     * Discover actual shared/removable volumes rather than hard-coding a single
     * emulated-storage path. Root-private locations are appended only when the
     * currently selected execution route is privileged.
     */
    fun discoverLocations(rootAvailable: Boolean): List<StorageLocation> {
        val locations = mutableListOf<StorageLocation>()
        val seen = mutableSetOf<String>()

        fun directUsability(path: String, requiresRoot: Boolean): LocationUsability {
            RootPathPolicy.restrictedWriteReason(path)?.let { reason ->
                return LocationUsability(false, reason)
            }
            if (!requiresRoot && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && state() == AllFilesAccessState.NeedsGrant) {
                return LocationUsability(false, "Android all-files access is not granted for direct filesystem browsing.")
            }
            return LocationUsability(true, null)
        }

        fun add(location: StorageLocation) {
            val normalized = RootPathPolicy.canonicalize(location.path)
            val usability = if (location.mounted == false) LocationUsability(false, "Volume is not mounted.")
                else directUsability(normalized, location.requiresRoot)
            if (seen.add(normalized)) {
                locations += location.copy(
                    path = normalized,
                    usableForDirectFileAccess = usability.usable,
                    unavailableReason = usability.reason,
                )
            }
        }

        add(StorageLocation("shared", "Internal storage", BkxStorageLocations.SHARED_STORAGE, StorageLocationKind.Shared, false))

        val manager = appContext.getSystemService(StorageManager::class.java)
        val volumes = runCatching { manager?.storageVolumes.orEmpty() }.getOrDefault(emptyList())
        val removable = mutableListOf<RemovableMountObservation>()
        fun label(volume: android.os.storage.StorageVolume): String =
            runCatching { volume.getDescription(appContext) }.getOrNull().orEmpty()
        fun state(value: String): VolumeMountState = when (value) {
            Environment.MEDIA_MOUNTED -> VolumeMountState.ReadWrite
            Environment.MEDIA_MOUNTED_READ_ONLY -> VolumeMountState.ReadOnly
            else -> VolumeMountState.Unavailable
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            volumes.forEach { volume ->
                val path = volume.directory?.absolutePath ?: return@forEach
                if (volume.isPrimary || path == BkxStorageLocations.SHARED_STORAGE || path == "/storage/self/primary") return@forEach
                if (volume.isRemovable) {
                    removable += RemovableMountObservation(path, volume.uuid, label(volume), state(volume.state), VolumeObservationSource.StorageVolume)
                } else {
                    add(StorageLocation("shared:$path", label(volume).ifBlank { "Storage volume" }, path, StorageLocationKind.Shared, false,
                        mounted = state(volume.state) != VolumeMountState.Unavailable, readOnlyMount = state(volume.state) == VolumeMountState.ReadOnly))
                }
            }
        }
        // API 24–29 and vendor compatibility: identify a real StorageVolume owning this app's external directory.
        // An old directory or a path-looking string alone never proves a mounted device.
        runCatching { appContext.getExternalFilesDirs(null) }.getOrDefault(emptyArray()).filterNotNull().forEach { directory ->
            val root = RemovableVolumePolicy.externalDirectoryRoot(directory.absolutePath, appContext.packageName) ?: return@forEach
            val volume = runCatching { manager?.getStorageVolume(directory) }.getOrNull() ?: return@forEach
            if (!volume.isRemovable || volume.isPrimary) return@forEach
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && volume.directory?.absolutePath?.let { it != root } == true) return@forEach
            val volumeState = state(volume.state)
            val directoryState = runCatching { state(Environment.getExternalStorageState(directory)) }.getOrDefault(VolumeMountState.Unavailable)
            val observedState = if (volumeState == directoryState) volumeState else VolumeMountState.Unavailable
            removable += RemovableMountObservation(root, volume.uuid, label(volume), observedState, VolumeObservationSource.AppExternalDirectory)
        }
        RemovableVolumePolicy.discover(removable).forEach { mount ->
            add(StorageLocation(mount.id, mount.label, mount.endpoint.mountPath, StorageLocationKind.Removable, false,
                volumeUuid = mount.endpoint.volumeUuid, mounted = mount.state != VolumeMountState.Unavailable,
                readOnlyMount = mount.state == VolumeMountState.ReadOnly))
        }

        if (rootAvailable) {
            BkxStorageLocations.rootPrivateDefaults().forEach(::add)
        }
        return locations
    }

    /** Read-only, fresh discovery. Root visibility and individual provider reachability
     * are deliberately not inferred from app-process filesystem permission checks.
     * Invoke from a background worker. No provider I/O, authorization or USB mounting.
     */
    fun discoverEndpointCapabilities(
        rootAvailable: Boolean,
        rcloneSnapshot: RcloneConfigSnapshot? = null,
        rcloneRuntimeAvailable: Boolean? = null,
        rcloneConfigAvailable: Boolean? = null,
        skybindScope: StorageEndpoint.Skybind? = null,
    ): List<StorageCatalogEntry> = buildList {
        discoverLocations(rootAvailable).forEach { location ->
            val endpoint = location.storageEndpoint
            val writeReason = RootPathPolicy.restrictedWriteReason(location.path)
            val observation = if (location.requiresRoot || !location.usableForDirectFileAccess || location.mounted == false) {
                LocalStorageObservation(mounted = location.mounted, readOnlyMount = location.readOnlyMount)
            } else {
                runCatching {
                    val file = File(location.path)
                    val exists = file.exists()
                    LocalStorageObservation(
                        exists = exists,
                        directory = if (exists) file.isDirectory else null,
                        readable = if (exists) file.canRead() else null,
                        writable = if (exists) file.canWrite() else null,
                        freeBytes = if (exists && file.totalSpace > 0L) file.usableSpace else null,
                        mounted = location.mounted,
                        readOnlyMount = location.readOnlyMount,
                    )
                }.getOrElse { LocalStorageObservation(mounted = location.mounted, readOnlyMount = location.readOnlyMount) }
            }
            val fallback = rootAvailable && !location.requiresRoot
            val label = if (fallback) "${location.label} · root fallback if needed" else location.label
            add(StorageCatalogEntry(label, StorageCapabilityDiscovery.local(
                endpoint,
                routeAvailable = if (location.requiresRoot) rootAvailable else hasAllFilesAccess(),
                restrictedWriteReason = writeReason,
                observation = observation,
                rootFallbackAvailable = fallback,
            ), rootFallbackLabel = fallback))
        }
        // URI grants are owned by Android; a grant is not proof of provider reachability.
        runCatching { appContext.contentResolver.persistedUriPermissions }.getOrDefault(emptyList()).forEach { grant ->
            val endpoint = runCatching {
                if (com.mikeyphw.bkx.android.core.files.isProviderTreeRoot(grant.uri.toString())) StorageEndpoint.SafTree(grant.uri.toString())
                else StorageEndpoint.SafDocument(grant.uri.toString())
            }.getOrNull() ?: return@forEach
            // Keep opaque provider identity distinct. Actual display names are obtained during staging.
            val kind = if (endpoint is StorageEndpoint.SafTree) "Granted provider folder" else "Granted provider document"
            val identifier = grant.uri.lastPathSegment.orEmpty().filterNot { it.isISOControl() }.take(100)
            val provider = grant.uri.authority.orEmpty().take(100)
            val label = listOf(kind, provider, identifier).filter { it.isNotBlank() }.joinToString(" · ")
            add(StorageCatalogEntry(label, StorageCapabilityDiscovery.saf(endpoint, grant.isReadPermission, writeGrant = grant.isWritePermission),
                PersistedGrantObservation(grant.isReadPermission, grant.isWritePermission)))
        }
        rcloneSnapshot?.profiles.orEmpty().forEach { profile ->
            val endpoint = if (profile.managedByBkx) StorageEndpoint.Rclone(BKX_GOOGLE_DRIVE_ROOT_URI) else profile.storageEndpoint ?: return@forEach
            val label = if (profile.managedByBkx) "Google Drive · BKX" else profile.name
            add(StorageCatalogEntry(label, StorageCapabilityDiscovery.rclone(endpoint, rcloneRuntimeAvailable, rcloneConfigAvailable)))
        }
        skybindScope?.let { add(StorageCatalogEntry(it.remote, StorageCapabilityDiscovery.skybind(it))) }
    }

    /** Bounded roots used by archive.list. We search BKX folders, not whole disks. */
    fun archiveSearchRoots(rootAvailable: Boolean): List<String> = discoverLocations(rootAvailable)
        .filter { (!it.requiresRoot || rootAvailable) && it.mounted != false }
        .mapNotNull { location ->
            when (location.kind) {
                StorageLocationKind.Shared,
                StorageLocationKind.Removable -> when (val endpoint = location.storageEndpoint) {
                    is StorageEndpoint.NativePath -> File(endpoint.path, "BKX").absolutePath
                    is StorageEndpoint.RemovableVolume -> File(endpoint.mountPath, "BKX").absolutePath
                    else -> null
                }
                StorageLocationKind.TermuxHome,
                StorageLocationKind.TermuxPrefix,
                StorageLocationKind.RootPrivate -> null
            }
        }
        .distinct()

    fun grantIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            "package:${appContext.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun openGrantSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val intent = grantIntent() ?: return false
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                appContext.startActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
        }
    }

    private data class LocationUsability(val usable: Boolean, val reason: String?)

}
