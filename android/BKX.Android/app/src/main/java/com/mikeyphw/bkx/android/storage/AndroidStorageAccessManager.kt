package com.mikeyphw.bkx.android.storage

import android.provider.DocumentsContract
import com.mikeyphw.bkx.android.core.files.LocalStorageObservation
import com.mikeyphw.bkx.android.core.files.StorageCapabilityDiscovery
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
            val usability = directUsability(normalized, location.requiresRoot)
            if (seen.add(normalized)) {
                locations += location.copy(
                    path = normalized,
                    usableForDirectFileAccess = usability.usable,
                    unavailableReason = usability.reason,
                )
            }
        }

        add(StorageLocation("shared", "Internal storage", BkxStorageLocations.SHARED_STORAGE, StorageLocationKind.Shared, false))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = appContext.getSystemService(StorageManager::class.java)
            manager?.storageVolumes.orEmpty().forEachIndexed { index, volume ->
                val directory = volume.directory ?: return@forEachIndexed
                val path = directory.absolutePath
                if (path == BkxStorageLocations.SHARED_STORAGE || path == "/storage/self/primary") return@forEachIndexed
                add(
                    StorageLocation(
                        id = "volume-$index",
                        label = runCatching { volume.getDescription(appContext) }.getOrNull().orEmpty().ifBlank {
                            if (volume.isRemovable) "Removable storage" else "Storage volume"
                        },
                        path = path,
                        kind = if (volume.isRemovable) StorageLocationKind.Removable else StorageLocationKind.Shared,
                        requiresRoot = false,
                        volumeUuid = volume.uuid?.takeIf { value -> value.isNotBlank() && value.none { it.isISOControl() || it == '/' || it == '\\' } },
                        mounted = volume.state == Environment.MEDIA_MOUNTED || volume.state == Environment.MEDIA_MOUNTED_READ_ONLY,
                        readOnlyMount = volume.state == Environment.MEDIA_MOUNTED_READ_ONLY,
                    ),
                )
            }
        }

        // API 24-29 fallback and an additional compatibility source on vendor
        // builds which do not expose a directory on StorageVolume.
        appContext.getExternalFilesDirs(null).forEachIndexed { index, directory ->
            val root = directory?.volumeRootFromAppExternalDir() ?: return@forEachIndexed
            if (root == BkxStorageLocations.SHARED_STORAGE) return@forEachIndexed
            add(
                StorageLocation(
                    id = "external-$index",
                    label = "Removable storage",
                    path = root,
                    kind = StorageLocationKind.Removable,
                    requiresRoot = false,
                ),
            )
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
            add(StorageCatalogEntry(location.label, StorageCapabilityDiscovery.local(
                endpoint,
                routeAvailable = if (location.requiresRoot) rootAvailable else hasAllFilesAccess(),
                restrictedWriteReason = writeReason,
                observation = observation,
            )))
        }
        // URI grants are owned by Android; a grant is not proof of provider reachability.
        runCatching { appContext.contentResolver.persistedUriPermissions }.getOrDefault(emptyList()).forEach { grant ->
            val endpoint = runCatching {
                if (DocumentsContract.isTreeUri(grant.uri)) StorageEndpoint.SafTree(grant.uri.toString())
                else StorageEndpoint.SafDocument(grant.uri.toString())
            }.getOrNull() ?: return@forEach
            // Keep opaque provider identity distinct. Actual display names are obtained during staging.
            val kind = if (endpoint is StorageEndpoint.SafTree) "Granted provider folder" else "Granted provider document"
            val identifier = grant.uri.lastPathSegment.orEmpty().filterNot { it.isISOControl() }.take(100)
            val provider = grant.uri.authority.orEmpty().take(100)
            val label = listOf(kind, provider, identifier).filter { it.isNotBlank() }.joinToString(" · ")
            add(StorageCatalogEntry(label, StorageCapabilityDiscovery.saf(endpoint, grant.isReadPermission, writeGrant = grant.isWritePermission)))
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
        .filter { !it.requiresRoot || rootAvailable }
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

    private fun File.volumeRootFromAppExternalDir(): String? {
        val absolute = absolutePath
        val marker = "/Android/data/"
        val markerIndex = absolute.indexOf(marker)
        return absolute.takeIf { markerIndex > 0 }?.substring(0, markerIndex)
    }
}
