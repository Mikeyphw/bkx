package com.mikeyphw.bkx.android.core.files

import java.net.URI

/** Location identity, not authorization. Only the existing execution routes perform I/O.
 * Provider identifiers are opaque: no conversion to a guessed filesystem path.
 */
sealed interface StorageEndpoint {
    val route: StorageRoute

    data class NativePath(val path: String) : StorageEndpoint {
        init { requireLocalPath(path) }
        override val route = StorageRoute.Native
    }

    data class PrivilegedPath(val path: String) : StorageEndpoint {
        init { requireLocalPath(path) }
        override val route = StorageRoute.Root
    }

    data class SafDocument(val uri: String) : StorageEndpoint {
        init { requireContentUri(uri); require(!isProviderTreeRoot(uri)) { "A provider tree is not a document identity." } }
        override val route = StorageRoute.Saf
    }

    data class SafTree(val uri: String) : StorageEndpoint {
        init { requireContentUri(uri); require(isProviderTreeRoot(uri)) { "Expected an exact provider tree root." } }
        override val route = StorageRoute.Saf
    }

    /** A current mount observation, not yet an authorized persistent job binding.
     * UUID may be absent, duplicated or change after formatting. A mount path is never a UUID.
     */
    data class RemovableVolume(
        val mountPath: String,
        val volumeUuid: String?,
        val kind: RemovableKind = RemovableKind.Unknown,
        val privileged: Boolean = false,
        val mountIdentity: String? = null,
    ) : StorageEndpoint {
        init {
            requireLocalPath(mountPath)
            require(mountPath != "/") { "A removable volume cannot be the filesystem root." }
            require(mountIdentity == null || (privileged && mountIdentity.matches(Regex("[a-f0-9]{64}")))) { "Invalid privileged mount identity." }
            require(volumeUuid == null || (volumeUuid.isNotBlank() && volumeUuid.none { it.isISOControl() || it == '/' || it == '\\' }))
        }
        override val route = if (privileged) StorageRoute.Root else StorageRoute.Native
    }

    data class Rclone(val location: String) : StorageEndpoint {
        init {
            require(RCLONE_LOCATION.matches(location)) { "Expected a credential-free rclone location." }
            val uri = runCatching { URI(location.replace(" ", "%20")) }.getOrNull()
            require(uri != null) { "Invalid remote URI." }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            require(uri.path?.contains('\u0000') != true) { "Invalid remote path." }
        }
        override val route = StorageRoute.Rclone
    }

    /** R1 read-only metadata scope. Never a native rclone URI or a stored grant/token. */
    data class Skybind(val remote: String, val relativePath: String = "") : StorageEndpoint {
        init {
            require(SKYBIND_REMOTE.matches(remote)) { "Invalid Skybind remote." }
            require(isValidSkybindPath(relativePath)) {
                "Invalid Skybind relative path."
            }
        }
        override val route = StorageRoute.Skybind
    }

    companion object {
        private val RCLONE_LOCATION = Regex("^rclone://[A-Za-z0-9._-]+(?:/[^?#\\u0000]*)?$", RegexOption.IGNORE_CASE)
        private val SKYBIND_REMOTE = Regex("[A-Za-z][A-Za-z0-9_-]{0,62}")

        internal fun isValidSkybindPath(path: String): Boolean =
            path.length <= 4096 && !path.startsWith('/') &&
                path.none { it in "\\:%?#" || it.isISOControl() } &&
                (path.isEmpty() || path.split('/').all { it.isNotEmpty() && it != "." && it != ".." })

        private fun requireLocalPath(path: String) {
            require(path.startsWith('/') && '\u0000' !in path) { "Expected an absolute filesystem path." }
        }

        private fun requireContentUri(value: String) {
            val uri = runCatching { URI(value) }.getOrNull()
            require(uri != null && uri.scheme == "content" && !uri.rawAuthority.isNullOrBlank() && uri.rawFragment == null) {
                "Expected an opaque content:// URI."
            }
        }

        /** Compatibility projection only. Does not rewrite or reinterpret existing serialized paths.
         * Relative legacy inputs remain owned by the existing engine, rather than guessed here.
         */
        fun fromLegacyLocation(value: String, rootSensitive: Boolean = false): StorageEndpoint? =
            runCatching {
                when {
                    value.startsWith("rclone://", ignoreCase = true) -> Rclone(value)
                    value.startsWith('/') && rootSensitive -> PrivilegedPath(value)
                    value.startsWith('/') -> NativePath(value)
                    else -> null
                }
            }.getOrNull()
    }
}

enum class StorageRoute { Native, Root, Saf, Rclone, Skybind }
enum class RemovableKind { Usb, Sd, Unknown }

enum class StorageCapability {
    Read, List, Metadata, Write, Seek, Rename, Delete, FreeSpace, PreserveMetadata, AtomicPublication, FileSizeLimit,
}

/** Positive observations are scoped to their endpoint and instant, not a durable grant. */
enum class CapabilityState { Available, Unavailable, Unknown }

data class CapabilityAssessment(val state: CapabilityState, val reason: String) {
    init { require(reason.isNotBlank()) }
}

/** Complete, immutable capability roster; missing evidence is Unknown, never optimistic support. */
class StorageCapabilityReport(
    val endpoint: StorageEndpoint,
    observations: Map<StorageCapability, CapabilityAssessment> = emptyMap(),
    val freeBytes: Long? = null,
    val maxFileBytes: Long? = null,
    val filesystemType: String? = null,
) {
    private val assessments = observations.toMap()
    init {
        require(maxFileBytes == null || (maxFileBytes > 0 && get(StorageCapability.FileSizeLimit).state == CapabilityState.Available))
        require(freeBytes == null || freeBytes >= 0)
        require(freeBytes == null || get(StorageCapability.FreeSpace).state == CapabilityState.Available)
    }
    operator fun get(capability: StorageCapability): CapabilityAssessment = assessments[capability]
        ?: CapabilityAssessment(CapabilityState.Unknown, "Not independently observed for this endpoint.")
    fun all(): Map<StorageCapability, CapabilityAssessment> = StorageCapability.entries.associateWith(::get)
}

/** OS-owned persisted URI permission bits observed during catalog discovery. These are
 * neither durable authorization nor proof that a provider can open or publish content. */
data class PersistedGrantObservation(val read: Boolean, val write: Boolean)

/** Label and point-in-time capability evidence, for a future picker or diagnostics. */
data class StorageCatalogEntry(
    val label: String,
    val capabilities: StorageCapabilityReport,
    val persistedGrant: PersistedGrantObservation? = null,
    val rootFallbackLabel: Boolean = false,
) {
    init {
        require(label.isNotBlank())
        require(persistedGrant == null || capabilities.endpoint.route == StorageRoute.Saf)
    }
    val endpoint: StorageEndpoint get() = capabilities.endpoint
}

/** Non-mutating evidence supplied by the owning transport. No privilege changes or remote probes. */
data class LocalStorageObservation(
    val exists: Boolean? = null,
    val directory: Boolean? = null,
    val readable: Boolean? = null,
    val writable: Boolean? = null,
    val freeBytes: Long? = null,
    val mounted: Boolean? = null,
    val readOnlyMount: Boolean = false,
    val maxFileBytes: Long? = null,
    val filesystemType: String? = null,
    val posixMetadataUnavailable: Boolean = false,
) {
    init { require(freeBytes == null || freeBytes >= 0) }
}

object StorageCapabilityDiscovery {
    private fun available(reason: String) = CapabilityAssessment(CapabilityState.Available, reason)
    private fun unavailable(reason: String) = CapabilityAssessment(CapabilityState.Unavailable, reason)
    private fun unknown(reason: String) = CapabilityAssessment(CapabilityState.Unknown, reason)
    private val writeOperations = setOf(StorageCapability.Write, StorageCapability.Rename, StorageCapability.Delete, StorageCapability.AtomicPublication)
    private val accessOperations = StorageCapability.entries.toSet()

    fun local(
        endpoint: StorageEndpoint,
        routeAvailable: Boolean?,
        restrictedWriteReason: String?,
        observation: LocalStorageObservation = LocalStorageObservation(),
        rootFallbackAvailable: Boolean = false,
    ): StorageCapabilityReport {
        require(endpoint.route == StorageRoute.Native || endpoint.route == StorageRoute.Root)
        val values = mutableMapOf<StorageCapability, CapabilityAssessment>()
        val mayFallback = endpoint.route == StorageRoute.Native && rootFallbackAvailable
        if (observation.mounted == false || (!mayFallback && (routeAvailable == false || observation.exists == false))) {
            val reason = when {
                routeAvailable == false -> "Required filesystem access route is unavailable."
                observation.mounted == false -> "Volume is not mounted."
                else -> "Location is not visible to the current route."
            }
            accessOperations.forEach { values[it] = unavailable(reason) }
            return StorageCapabilityReport(endpoint, values)
        }
        if (observation.exists == true) values[StorageCapability.Metadata] = available("Filesystem metadata observed by the selected route.")
        // Permission predicates are advisory, not proof that a file can be opened or a tree listed.
        if (observation.readable == false && !mayFallback) {
            values[StorageCapability.Read] = unavailable("Filesystem read-permission probe failed.")
            values[StorageCapability.List] = unavailable("Filesystem read-permission probe failed.")
        } else if (observation.directory == false) {
            values[StorageCapability.List] = unavailable("Location is not a directory.")
        }
        val writeBlock = restrictedWriteReason ?: when {
            observation.readOnlyMount -> "Volume is mounted read-only."
            observation.writable == false && !mayFallback -> "Filesystem write-permission probe failed."
            else -> null
        }
        if (writeBlock != null) writeOperations.forEach { values[it] = unavailable(writeBlock) }
        observation.freeBytes?.let { values[StorageCapability.FreeSpace] = available("Filesystem capacity was observed.") }
        observation.maxFileBytes?.let { values[StorageCapability.FileSizeLimit] = available("A filesystem file-size ceiling was observed; quotas and write permissions still apply.") }
        if (observation.posixMetadataUnavailable) values[StorageCapability.PreserveMetadata] = unavailable("Independent POSIX permissions are not supported by this filesystem.")
        return StorageCapabilityReport(endpoint, values, observation.freeBytes, observation.maxFileBytes, observation.filesystemType)
    }

    fun saf(
        endpoint: StorageEndpoint,
        readGrant: Boolean?,
        stagedReadObserved: Boolean = false,
        writeGrant: Boolean? = null,
    ): StorageCapabilityReport {
        require(endpoint is StorageEndpoint.SafDocument || endpoint is StorageEndpoint.SafTree)
        val values = mutableMapOf<StorageCapability, CapabilityAssessment>()
        if (endpoint !is StorageEndpoint.SafTree || readGrant != true || writeGrant != true) {
            val reason = "A provider destination requires a tree and current read/write grants."
            writeOperations.forEach { values[it] = unavailable(reason) }
        } else {
            values[StorageCapability.Write] = unknown("Provider creation and write access must be verified during publication.")
            values[StorageCapability.Rename] = unknown("Provider rename support must be observed on a newly created folder.")
            values[StorageCapability.Delete] = unknown("Provider cleanup support must be observed on the transaction folder.")
            values[StorageCapability.AtomicPublication] = unavailable("DocumentsProvider does not guarantee atomic rename semantics.")
        }
        if (readGrant == false) {
            values[StorageCapability.Read] = unavailable("No current provider read grant.")
            values[StorageCapability.Metadata] = unavailable("No current provider read grant.")
            values[StorageCapability.List] = unavailable("No current provider read grant.")
        } else if (stagedReadObserved) {
            values[StorageCapability.Read] = available("Content was read by the provider staging route.")
            if (endpoint is StorageEndpoint.SafTree) values[StorageCapability.List] = available("Provider tree traversal completed during staging.")
        }
        if (endpoint is StorageEndpoint.SafDocument) values[StorageCapability.List] = unavailable("A document is not a tree.")
        return StorageCapabilityReport(endpoint, values)
    }

    fun rclone(endpoint: StorageEndpoint.Rclone, runtimeAvailable: Boolean?, configAvailable: Boolean?): StorageCapabilityReport {
        val values = mutableMapOf<StorageCapability, CapabilityAssessment>()
        if (runtimeAvailable == false || configAvailable == false) {
            val reason = if (runtimeAvailable == false) "Rclone runtime is unavailable." else "Rclone configuration is unavailable."
            accessOperations.forEach { values[it] = unavailable(reason) }
        }
        // A configured remote and installed binary do not prove reachability or backend features.
        return StorageCapabilityReport(endpoint, values)
    }

    fun skybind(endpoint: StorageEndpoint.Skybind): StorageCapabilityReport {
        val values = accessOperations.associateWith { capability ->
            when (capability) {
                StorageCapability.Metadata, StorageCapability.List -> unknown("Requires a fresh operator-approved Skybind R1 request.")
                else -> unavailable("Skybind R1 exposes read-only metadata, not this operation.")
            }
        }
        return StorageCapabilityReport(endpoint, values)
    }
}
