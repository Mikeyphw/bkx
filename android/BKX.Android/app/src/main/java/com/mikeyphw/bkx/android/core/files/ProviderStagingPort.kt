package com.mikeyphw.bkx.android.core.files

/** Picker results carry only read permission; destination permissions are a separate contract. */
data class ProviderReadSelection(val uri: String, val kind: UserSelectionKind, val persistable: Boolean = false) {
    init {
        require(ContentUriPathPolicy.isContentUri(uri))
        require(isProviderTreeRoot(uri) == (kind == UserSelectionKind.Tree)) { "Provider selection kind must match its URI." }
        if (kind == UserSelectionKind.Tree) StorageEndpoint.SafTree(uri) else StorageEndpoint.SafDocument(uri)
    }
}

/** A tree-scoped document URI is still a document, not a tree root. IDs remain opaque. */
fun isProviderTreeRoot(uri: String): Boolean = runCatching {
    val parsed = java.net.URI(uri)
    val parts = parsed.rawPath.orEmpty().split('/')
    parsed.scheme == "content" && !parsed.rawAuthority.isNullOrBlank() &&
        parsed.rawFragment == null && parts.size == 3 && parts[0].isEmpty() && parts[1] == "tree" && parts[2].isNotEmpty()
}.getOrDefault(false)

/** Result of materializing provider-only content into BKX's private filesystem. */
data class ProviderStagedItem(
    val sourceUri: String,
    val displayName: String,
    val stagedPath: String,
    val kind: UserSelectionKind,
    val filesCopied: Long,
    val bytesCopied: Long,
    val sha256: String? = null,
    val leaseId: String,
    val leaseExpiresAtEpochMillis: Long,
    val grant: PersistedUriGrantRecord? = null,
) {
    val storageEndpoint: StorageEndpoint get() = when (kind) {
        UserSelectionKind.Document -> StorageEndpoint.SafDocument(sourceUri)
        UserSelectionKind.Tree -> StorageEndpoint.SafTree(sourceUri)
    }
    val engineEndpoint: StorageEndpoint get() = StorageEndpoint.NativePath(stagedPath)
    val stagingCapabilities: StorageCapabilityReport get() = StorageCapabilityDiscovery.saf(
        storageEndpoint, readGrant = grant?.let { it.state == UriGrantState.Active && it.read }, stagedReadObserved = true,
    )

    init {
        require(ContentUriPathPolicy.isContentUri(sourceUri))
        // Validate the typed identity at construction, not only when projected for display.
        storageEndpoint
        require(displayName.isNotBlank())
        require(stagedPath.startsWith("/"))
        require(!ContentUriPathPolicy.isContentUri(stagedPath))
        require(filesCopied >= 0L)
        require(bytesCopied >= 0L)
        require(leaseId.isNotBlank())
        require(leaseExpiresAtEpochMillis > 0L)
        require(grant == null || (grant.uri == sourceUri && grant.kind == kind && grant.read))
    }
}

/** Secondary fallback for DocumentsProvider resources which have no real path. */
interface ProviderStagingPort {
    /** Reuse only an actual persisted read grant; acquire only on a fresh explicit picker result. */
    fun prepareReadSelection(selection: ProviderReadSelection): PersistedUriGrantRecord? = null
    fun hasPersistedReadGrant(uri: String): Boolean = false
    /** Bookmark repair never stages data, creates output leases or releases other grants. */
    fun hasPersistedBookmarkGrant(uri: String, write: Boolean): Boolean = !write && hasPersistedReadGrant(uri)
    fun reauthorizeBookmark(selection: ProviderReadSelection, write: Boolean): Boolean {
        if (write || !selection.persistable) return false
        prepareReadSelection(selection)
        return hasPersistedBookmarkGrant(selection.uri, false)
    }
    fun validateStagedSource(leaseId: String, path: String, expiresAt: Long): Boolean = false
    suspend fun inspectStreamingDocument(uri: String, maxBytes: Long = MAX_PROVIDER_STAGED_BYTES): ProviderStreamSelection? = null
    fun lookupStreamingDocument(id: String): ProviderStreamSelection? = null
    fun releaseStreamingDocument(id: String) { }
    suspend fun stageDocument(uri: String, maxBytes: Long = MAX_PROVIDER_STAGED_BYTES): ProviderStagedItem
    suspend fun stageTree(uri: String, maxBytes: Long = MAX_PROVIDER_STAGED_BYTES): ProviderStagedItem
    fun releaseStagingLease(leaseId: String): Boolean = false
    fun isStagingLeaseActive(leaseId: String): Boolean = false
}

/** Transient app-only selection. The Go wire receives only the opaque identity, name and size. */
data class ProviderDocumentRef(val id: String, val name: String, val size: Long) {
    init {
        require(Regex("[0-9a-f]{32}").matches(id))
        require(name.isNotBlank() && name == name.trim() && name !in setOf(".", "..") && name.none { it == '/' || it == '\\' || it.isISOControl() } && name.toByteArray(Charsets.UTF_8).size <= 255)
        require(size in 0..MAX_PROVIDER_STAGED_BYTES)
    }
}

data class ProviderStreamSelection(val ref: ProviderDocumentRef, val uri: String, val grant: PersistedUriGrantRecord?, val expiresAt: Long) {
    override fun toString(): String = "ProviderStreamSelection(ref=$ref, expiresAt=$expiresAt)"
    init { StorageEndpoint.SafDocument(uri); require(grant == null || (grant.uri == uri && grant.read && grant.kind == UserSelectionKind.Document)); require(expiresAt > 0) }
}
