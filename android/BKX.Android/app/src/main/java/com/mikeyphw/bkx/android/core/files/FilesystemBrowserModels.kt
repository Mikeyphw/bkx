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
    private const val sharedRoot = "/storage/emulated/0"

    /** A navigation hint is not a grant. Keep opaque identities and private staging out of native browsing. */
    fun initialBrowsePath(target: FilesystemSelectionTarget, hint: String, boundary: String?): String {
        if (target == FilesystemSelectionTarget.RepositoryManagedDrive && boundary != BKX_GOOGLE_DRIVE_ROOT_URI) return ""
        if (hint.startsWith("content:", ignoreCase = true) || hint.startsWith("bkx-volume:", ignoreCase = true) ||
            SavedStoragePolicy.isPrivateTransientPath(hint)) return boundary.orEmpty()
        return hint.takeIf { acceptsPath(target, it, boundary) }
            ?: boundary?.takeIf { acceptsPath(target, it, boundary) }
            ?: if (target.remoteOnly) "" else sharedRoot
    }

    /** Start at a containing folder without truncating an authority or crossing a storage root. */
    fun savedSourceBrowseHint(target: FilesystemSelectionTarget, value: String): String {
        val path = savedPaths(value).firstOrNull() ?: return sharedRoot
        if (!acceptsPath(target, path) || SavedStoragePolicy.isPrivateTransientPath(path)) return path
        val trimmed = path.trimEnd('/')
        if (path.startsWith("rclone://", ignoreCase = true)) {
            if (trimmed.indexOf('/', "rclone://".length) < 0) return path
            return trimmed.substringBeforeLast('/').takeIf { acceptsPath(target, it) } ?: path
        }
        if (trimmed in listOf("", sharedRoot, "/sdcard", "/storage/self/primary") ||
            RemovableVolumePolicy.publicRoot(trimmed) != null || RemovableVolumePolicy.privilegedRoot(trimmed) != null) return path
        return trimmed.substringBeforeLast('/').ifBlank { "/" }.takeIf { acceptsPath(target, it) } ?: path
    }

    fun backupDestinationTarget(archive: Boolean): FilesystemSelectionTarget =
        if (archive) FilesystemSelectionTarget.BackupArchiveDestination else FilesystemSelectionTarget.BackupDestination

    fun allowsMultipleProviderDocuments(target: FilesystemSelectionTarget, kind: PickerProviderKind): Boolean =
        target == FilesystemSelectionTarget.BackupSource && kind == PickerProviderKind.Document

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

/** Page requests are bound to the exact published listing, not just a pathname. */
data class FilesystemPageRequest(val requestId: String, val path: String, val showHidden: Boolean, val revision: Long, val offset: Int, val replay: Boolean = false)

/** Validate opt-in structured results independently of presentation copy. Older runtimes
 * retain a conservative legacy reader; never downgrade an established structured listing. */
object FilesystemPaginationPolicy {
    const val PAGE_SIZE = 500
    const val LEGACY_PROJECTION_PAGE_SIZE = 64
    const val MAX_INDEXED_ENTRIES = 500_000
    // Ordinary legacy browsing retains bounded windows. Explicit global projections
    // are captured by LegacyDirectoryProjection instead of accumulating a prefix.
    const val MAX_LEGACY_ROWS = 4_000
    const val MAX_LEGACY_TEXT_CHARS = 4 * 1024 * 1024

    fun legacyTextFits(previous: List<FilesystemBrowserEntry>, page: List<FilesystemBrowserEntry>, checkActive: () -> Unit = {}): Boolean {
        var remaining = MAX_LEGACY_TEXT_CHARS.toLong()
        for (rows in listOf(previous, page)) for (row in rows) {
            checkActive()
            remaining -= row.path.length.toLong() + row.name.length
            if (remaining < 0) return false
        }
        return true
    }

    /** A new-generation projection can meet a replaced/older runtime. Only a valid,
     * unprojected first response permits renegotiation. Never reuse its rows, fall back
     * on a malformed v2 response, or downgrade an existing snapshot continuation. */
    fun legacyProjectionFallback(offset: Int, received: Int, summary: String, requestedPath: String,
        showHidden: Boolean, snapshotId: String?, mountIdentity: String?, metadata: StructuredDirectoryPage?,
        projection: String, previousVersion: Int?, replay: Boolean, pageSize: Int = PAGE_SIZE): Boolean =
        offset == 0 && !replay && previousVersion == null && projection.isNotEmpty() &&
            (metadata == null || metadata.version == 1) &&
            readPage(0, received, summary, null, requestedPath, showHidden, snapshotId, mountIdentity,
                null, metadata, pageSize = pageSize)?.version?.let { it in 0..1 } == true

    private val countPrefix = Regex("^Listed ([0-9]+) of ([0-9]+) (entries in |remote entries\\.)")
    data class Page(val total: Int, val nextOffset: Int?, val resolvedPath: String? = null, val version: Int = 0)

    /** No display-summary parsing or inference about symbolic-link equivalence. */
    fun readPage(offset: Int, received: Int, summary: String, previousTotal: Int?, requestedPath: String,
        showHidden: Boolean, snapshotId: String?, mountIdentity: String?, previousResolvedPath: String?,
        metadata: StructuredDirectoryPage?, projection: String = "", previousVersion: Int? = null, replay: Boolean = false, pageSize: Int = PAGE_SIZE): Page? {
        if (pageSize !in 1..PAGE_SIZE) return null
        if (metadata == null) {
            if (projection.isNotEmpty() || replay || (previousVersion != null && previousVersion != 0) ||
                (offset > 0 && (previousVersion != 0 || previousResolvedPath == null))) return null
            return page(offset, received, summary, previousTotal, requestedPath, pageSize)?.takeIf {
                it.total <= MAX_INDEXED_ENTRIES && (previousResolvedPath == null || it.resolvedPath == previousResolvedPath)
            }
        }
        // Mixing a legacy first page with a structured continuation would leave the
        // actual enumerated directory of the first page unbound. Require a refresh.
        if ((offset > 0 || replay) && previousResolvedPath == null) return null
        val route = when {
            mountIdentity != null -> "privileged"
            requestedPath.startsWith("rclone://", ignoreCase = true) -> "remote"
            else -> "native"
        }
        if (metadata.version !in 1..2 || (previousVersion != null && metadata.version != previousVersion) ||
            (metadata.version == 1 && (projection.isNotEmpty() || replay)) || metadata.projection != projection ||
            (metadata.version == 2 && snapshotId.isNullOrEmpty()) || metadata.requestedPath != requestedPath || metadata.route != route ||
            metadata.showHidden != showHidden || metadata.snapshotId != snapshotId.orEmpty() ||
            metadata.mountIdentity != mountIdentity.orEmpty() || metadata.requestedLimit != pageSize ||
            metadata.effectiveLimit != pageSize || metadata.offset != offset || metadata.returned != received ||
            (previousResolvedPath != null && metadata.resolvedPath != previousResolvedPath)) return null
        if (route == "native") {
            if (!metadata.resolvedPath.startsWith('/') || metadata.resolvedPath.any { it == '\u0000' }) return null
        } else if (metadata.resolvedPath != requestedPath) return null
        val end = if (metadata.version == 2) {
            if (metadata.total !in 0..MAX_INDEXED_ENTRIES || offset < 0 || offset > metadata.total || (offset > 0 && offset == metadata.total) ||
                received !in 0..pageSize || received > metadata.total - offset ||
                (received == 0 && offset < metadata.total) ||
                ((offset > 0 || replay) && previousTotal == null) ||
                (previousTotal != null && previousTotal != metadata.total)) return null
            offset + received
        } else {
            if (metadata.total > MAX_INDEXED_ENTRIES) return null
            checkedEnd(offset, received, metadata.total, previousTotal, pageSize) ?: return null
        }
        if (metadata.hasMore != (end < metadata.total)) return null
        return Page(metadata.total, end.takeIf { it < metadata.total }, metadata.resolvedPath, metadata.version)
    }

    private fun checkedEnd(offset: Int, received: Int, total: Int, previousTotal: Int?, pageSize: Int): Int? {
        if (offset < 0 || offset % pageSize != 0 || received !in 0..pageSize ||
            (offset > 0 && previousTotal == null) || total < 0 || offset > total || (offset > 0 && offset == total) ||
            (previousTotal != null && previousTotal != total) || received != minOf(pageSize, total - offset)) return null
        return offset + received
    }

    fun page(offset: Int, received: Int, summary: String, previousTotal: Int?, requestedPath: String? = null, pageSize: Int = PAGE_SIZE): Page? {
        if (pageSize !in 1..PAGE_SIZE) return null
        val counts = countPrefix.find(summary) ?: return null
        val reported = counts.groupValues[1].toIntOrNull() ?: return null
        val total = counts.groupValues[2].toIntOrNull() ?: return null
        if (reported != received) return null
        val end = checkedEnd(offset, received, total, previousTotal, pageSize) ?: return null
        val remote = counts.groupValues[3] == "remote entries."
        if (requestedPath != null && remote != requestedPath.startsWith("rclone://", ignoreCase = true)) return null
        val marker = " More entries are available."
        val rawTail = summary.substring(counts.range.last + 1)
        // Legacy native summaries include an unescaped filename. A literal marker in a
        // confirmed directory name is not a continuation marker. Do not guess the identity
        // of an unrelated symlink target to disambiguate the old text protocol.
        val literalDirectory = !remote && requestedPath != null && rawTail.endsWith('.') &&
            StoragePathIdentity.same(rawTail.dropLast(1), requestedPath.trimEnd('/').ifEmpty { "/" })
        val hasMore = rawTail.endsWith(marker) && !literalDirectory
        if ((end < total) != hasMore) return null
        // An unknown symlink target ending in the marker is ambiguous on older
        // engines, including an intermediate page with no real continuation.
        if (!remote && hasMore && requestedPath != null &&
            !StoragePathIdentity.same(rawTail.removeSuffix(marker).dropLast(1), requestedPath.trimEnd('/').ifEmpty { "/" })) return null
        val tail = if (hasMore) rawTail.removeSuffix(marker) else rawTail
        if (remote) {
            if (tail.isNotEmpty()) return null
        } else if (!tail.startsWith('/') || !tail.endsWith('.') || tail.length < 2) return null
        // The textual protocol is inherently weaker. When the path is known, bind
        // the actual enumerated path for this generation and reject changes later.
        val resolved = requestedPath?.let { if (remote) it else tail.dropLast(1) }
        return Page(total, end.takeIf { it < total }, resolved)
    }

    /** Listing authority is confined to one directory, not just the picker target.
     * Compare decoded remote URI segments and the exact enumerated local parent. */
    fun immediateChild(path: String, directory: String): Boolean {
        if (directory.startsWith("rclone://", ignoreCase = true)) {
            val parent = runCatching { java.net.URI(directory.replace(" ", "%20")) }.getOrNull() ?: return false
            val child = runCatching { java.net.URI(path.replace(" ", "%20")) }.getOrNull() ?: return false
            if (!child.scheme.equals(parent.scheme, ignoreCase = true) || child.rawAuthority != parent.rawAuthority ||
                child.rawQuery != null || child.rawFragment != null) return false
            val prefix = parent.path.orEmpty().trimEnd('/') + "/"
            val relative = child.path.orEmpty().takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return false
            return relative.isNotEmpty() && relative !in listOf(".", "..") && '/' !in relative && '\\' !in relative
        }
        return path.startsWith('/') && path != "/" && path.substringAfterLast('/').let { it.isNotEmpty() && it !in listOf(".", "..") } &&
            path.substringBeforeLast('/').ifEmpty { "/" } == directory.trimEnd('/').ifEmpty { "/" }
    }

    data class WindowPlan(val replace: Boolean, val starts: List<Int>, val count: Int)
    /** Use only for an already validated request. A discarded window never owns a row again
     * without a fresh response bound to the same immutable index. */
    fun windowPlan(state: FilesystemBrowserUiState, offset: Int, continuation: Boolean, replay: Boolean): WindowPlan = when {
        !continuation -> WindowPlan(true, listOf(0), 1)
        !state.indexedListing -> if (state.legacyWindowed && state.windowPageCount >= state.windowCapacity)
            WindowPlan(true, listOf(offset), 1) else WindowPlan(false, state.windowStarts, state.windowPageCount + 1)
        replay -> WindowPlan(true, state.windowStarts.dropLast(1), 1)
        state.windowPageCount >= state.windowCapacity -> WindowPlan(true, state.windowStarts + offset, 1)
        else -> WindowPlan(false, state.windowStarts, state.windowPageCount + 1)
    }

    data class AdmittedWindow(val entries: List<FilesystemBrowserEntry>, val plan: WindowPlan,
        val legacyWindowed: Boolean, val legacyIdentities: LegacyDirectoryLedger)
    data class Admission(val window: AdmittedWindow? = null, val textExceeded: Boolean = false)

    /** A legacy engine can supply sequential fixed pages, but not an immutable globally
     * projected index. Keep full local projection for small folders and bounded forward
     * windows otherwise. All admitted identities remain covered across discarded windows.
     * The bounded digest ledger is a conservative duplicate detector, not a storage grant. */
    fun admitWindow(browser: FilesystemBrowserUiState, page: Page, offset: Int, continuation: Boolean,
        plan: WindowPlan, pageEntries: List<FilesystemBrowserEntry>, identityRows: List<FilesystemBrowserEntry> = pageEntries, trackLegacyIdentities: Boolean = true, checkActive: () -> Unit = {}): Admission {
        if (identityRows.any { checkActive(); !DirectoryText.valid(it.path) || !DirectoryText.valid(it.name) ||
                (page.resolvedPath != null && !immediateChild(it.path, page.resolvedPath)) }) return Admission()
        val rawKeys = HashSet<String>(identityRows.size)
        if (identityRows.any { checkActive(); !rawKeys.add(StoragePathIdentity.key(it.path)) }) return Admission()
        var effectivePlan = plan
        var old = if (plan.replace) emptyList() else browser.entries
        var windowed = false
        var ledger = LegacyDirectoryLedger.empty()
        if (page.version != 2) {
            if (trackLegacyIdentities) ledger = (if (continuation) browser.legacyIdentities else ledger).append(identityRows, checkActive)
                ?: return Admission()
            windowed = (continuation && browser.legacyWindowed) || page.total > MAX_LEGACY_ROWS
            if (!legacyTextFits(emptyList(), pageEntries, checkActive)) return Admission(textExceeded = true)
            if (!legacyTextFits(old, pageEntries, checkActive)) {
                windowed = true
                effectivePlan = WindowPlan(true, listOf(offset), 1)
                old = emptyList()
            }
        }
        val entries = merge(old, pageEntries, checkActive) ?: return Admission()
        return Admission(AdmittedWindow(entries, effectivePlan, windowed, ledger))
    }

    fun pauseProjection(state: FilesystemBrowserUiState, requestId: String, snapshotId: String, revision: Long): FilesystemBrowserUiState? =
        if (state.open && state.loading && state.projectionLoading && state.requestId == requestId && state.listingSnapshotId == snapshotId &&
            !state.volumeVerificationPending && !state.basketVerificationPending)
            state.copy(loading = false, entries = emptyList(), listedPath = null, nextOffset = null, loadingPage = null,
                projectionLoading = false, projectionPaused = true, listingRevision = revision) else null

    // Each published page remains immutable. Append a chunk instead of copying every
    // prior row and rebuilding a full identity map on every continuation.
    fun merge(previous: List<FilesystemBrowserEntry>, page: List<FilesystemBrowserEntry>, checkActive: () -> Unit = {}): List<FilesystemBrowserEntry>? {
        val base = if (previous is PagedFilesystemEntries) previous else PagedFilesystemEntries.empty().append(previous, checkActive) ?: return null
        return base.append(page, checkActive)
    }

    /** Only the in-flight continuation may restore its last confirmed rows. */
    fun pauseContinuation(state: FilesystemBrowserUiState, request: FilesystemPageRequest, revision: Long): FilesystemBrowserUiState? {
        if (request.replay || state.projectionIncomplete || state.projectionLoading || state.loadingPage != request || !state.loading || state.error != null || !state.open ||
            state.requestId != request.requestId || state.currentPath != request.path || state.showHidden != request.showHidden ||
            state.listingRevision != request.revision || state.listingSnapshotId == null) return null
        val restored = state.copy(loading = false, listedPath = state.currentPath, nextOffset = request.offset,
            listingRevision = revision, loadingPage = null, basketVerificationPending = false, basketValidationError = null)
        return restored.takeIf { it.nextPageRequest() != null }
    }

}

/** Immutable chunk index. Exact paths remain authoritative for actions; equivalent
 * keys only detect duplicate or ambiguous identities. Prior states never mutate. */
internal class PagedFilesystemEntries private constructor(
    private val chunks: List<Chunk>, override val size: Int,
) : AbstractList<FilesystemBrowserEntry>() {
    private data class Chunk(val start: Int, val rows: List<FilesystemBrowserEntry>, val keys: Map<String, FilesystemBrowserEntry>)
    companion object { fun empty() = PagedFilesystemEntries(emptyList(), 0) }
    fun byKey(key: String): FilesystemBrowserEntry? {
        for (chunk in chunks.asReversed()) chunk.keys[key]?.let { return it }
        return null
    }
    fun append(rows: List<FilesystemBrowserEntry>, checkActive: () -> Unit): PagedFilesystemEntries? {
        if (rows.isEmpty()) return this
        val keys = LinkedHashMap<String, FilesystemBrowserEntry>(rows.size)
        for (row in rows) {
            checkActive()
            val key = StoragePathIdentity.key(row.path)
            if (byKey(key) != null || keys.putIfAbsent(key, row) != null) return null
        }
        return PagedFilesystemEntries(chunks + Chunk(size, rows.toList(), keys), size + rows.size)
    }
    override fun get(index: Int): FilesystemBrowserEntry {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Entry index $index / $size")
        var low = 0
        var high = chunks.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val chunk = chunks[mid]
            when {
                index < chunk.start -> high = mid - 1
                index >= chunk.start + chunk.rows.size -> low = mid + 1
                else -> return chunk.rows[index - chunk.start]
            }
        }
        error("Invalid directory page index")
    }
    override fun iterator(): Iterator<FilesystemBrowserEntry> = chunks.asSequence().flatMap { it.rows.asSequence() }.iterator()
}

/** Compact immutable ledger for legacy paging. A 128-bit SHA-256 prefix binds each
 * admitted comparison key; collisions fail closed. Two longs per identity, at most
 * 500,000 identities (8 MB primitive storage); no old path or metadata objects retained.
 * Build on the background dispatcher; cancellation leaves the old ledger untouched. */
class LegacyDirectoryLedger private constructor(private val words: LongArray) {
    val size: Int get() = words.size / 2
    companion object { fun empty() = LegacyDirectoryLedger(LongArray(0)) }
    private data class Digest(val first: Long, val second: Long) : Comparable<Digest> {
        override fun compareTo(other: Digest): Int = first.compareTo(other.first).takeIf { it != 0 }
            ?: second.compareTo(other.second)
    }
    fun append(rows: List<FilesystemBrowserEntry>, checkActive: () -> Unit): LegacyDirectoryLedger? {
        if (rows.isEmpty()) return this
        if (rows.size > FilesystemPaginationPolicy.MAX_INDEXED_ENTRIES - size) return null
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val additions = rows.map { row ->
            checkActive()
            val bytes = java.nio.ByteBuffer.wrap(sha.digest(StoragePathIdentity.key(row.path).toByteArray(Charsets.UTF_8)))
            Digest(bytes.long, bytes.long)
        }.sorted()
        for (i in 1 until additions.size) if (additions[i] == additions[i - 1]) return null
        val combined = LongArray(words.size + 2 * additions.size)
        var a = 0; var b = 0; var out = 0
        while (a < words.size || b < additions.size) {
            if (out % 512 == 0) checkActive()
            val next = additions.getOrNull(b)
            val comparison = if (a == words.size) 1 else if (next == null) -1 else
                words[a].compareTo(next.first).takeIf { it != 0 } ?: words[a+1].compareTo(next.second)
            if (comparison == 0) return null
            if (comparison < 0) {
                combined[out++] = words[a++]; combined[out++] = words[a++]
            } else {
                val added = requireNotNull(next)
                combined[out++] = added.first; combined[out++] = added.second; b++
            }
        }
        checkActive()
        return LegacyDirectoryLedger(combined)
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
    val listingRevision: Long = 0L,
    val listingTotal: Int? = null,
    val listingSnapshotId: String? = null,
    val listingResolvedPath: String? = null,
    val loadingPage: FilesystemPageRequest? = null,
    val basketVerificationPending: Boolean = false,
    val basketValidationError: String? = null,
    val navigationHistory: StorageNavigationHistory = StorageNavigationHistory(),
    val listingVersion: Int = 0,
    val listingPageSize: Int = FilesystemPaginationPolicy.PAGE_SIZE,
    val listingProjection: String = "",
    val projectionLoading: Boolean = false,
    val projectionPaused: Boolean = false,
    // At most four ordinary pages, or one globally projected page, are held in the UI.
    // History holds only confirmed raw offsets, not discarded entry objects.
    val windowStarts: List<Int> = listOf(0),
    val windowPageCount: Int = 0,
    // Retain explicit criteria across protocol renegotiation and projection pause.
    val requestedProjectionCriteria: DirectoryProjectionCriteria? = null,
    val localProjectionCriteria: DirectoryProjectionCriteria? = null,
    val localProjectionComplete: Boolean = false,
    val legacyWindowed: Boolean = false,
    val legacyIdentities: LegacyDirectoryLedger = LegacyDirectoryLedger.empty(),
) {
    val indexedListing: Boolean get() = listingVersion == 2 || localProjectionComplete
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
    val projectionIncomplete: Boolean get() = localProjectionCriteria != null && !localProjectionComplete
    fun nextPageRequest(): FilesystemPageRequest? {
        val offset = nextOffset ?: return null
        val selectedTarget = target ?: return null
        if (requestId.isBlank() || offset <= 0 || (!indexedListing && (listingPageSize !in 1..FilesystemPaginationPolicy.PAGE_SIZE || offset % listingPageSize != 0)) ||
            listingTotal?.let { offset < it } != true || !listingCurrent || volumeVerificationPending ||
            !StoragePickerPolicy.acceptsPath(selectedTarget, currentPath, boundary)) return null
        if (RemovableVolumePolicy.isObservedVolumePath(currentPath)) {
            val mount = RemovableVolumePolicy.observedSelection(currentPath, storageCatalog)
            if (catalogRefreshing || !RemovableVolumePolicy.usable(mount, destination = false) ||
                (RemovableVolumePolicy.isPrivilegedVolumePath(currentPath) && (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity == null)) return null
        }
        return FilesystemPageRequest(requestId, currentPath, showHidden, listingRevision, offset)
    }
    val windowStart: Int get() = windowStarts.lastOrNull() ?: 0
    val windowCapacity: Int get() = if (listingProjection.isEmpty()) 4 else 1
    fun previousWindowRequest(): FilesystemPageRequest? {
        if (!indexedListing || windowStarts.size < 2 || !listingCurrent || listingSnapshotId == null ||
            requestId.isBlank() || target?.let { StoragePickerPolicy.acceptsPath(it, currentPath, boundary) } != true ||
            volumeVerificationPending || (RemovableVolumePolicy.isObservedVolumePath(currentPath) &&
                (catalogRefreshing || !RemovableVolumePolicy.usable(RemovableVolumePolicy.observedSelection(currentPath, storageCatalog), destination = false)))) return null
        return FilesystemPageRequest(requestId, currentPath, showHidden, listingRevision, windowStarts[windowStarts.lastIndex - 1], replay = true)
    }
    val choices: List<StoragePickerChoice> get() = target?.let { StoragePickerPolicy.catalogChoices(it, storageCatalog, boundary) }.orEmpty()
    val selectionIssue: String? get() = target?.let { StoragePickerPolicy.selectionIssue(it, currentPath, boundary, storageCatalog) }
    val canUseCurrentFolder: Boolean get() = !projectionIncomplete && listingCurrent && target?.allowCurrentFolder == true && selectionIssue == null && !volumeVerificationPending &&
        (!RemovableVolumePolicy.isObservedVolumePath(currentPath) || !catalogRefreshing)

    // A listing is immutable for its lifetime. Index once, reject ambiguous paths rather than
    // silently choosing one of several rows. Selection still rechecks route and freshness.
    private val uniqueEntriesByPath: Map<String, FilesystemBrowserEntry?> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildMap {
            for (entry in this@FilesystemBrowserUiState.entries) {
                val key = StoragePathIdentity.key(entry.path)
                put(key, if (containsKey(key)) null else entry)
            }
        }
    }
    // Keep selection bound to the exact published row; equivalent aliases only detect ambiguity.
    fun uniqueEntry(path: String): FilesystemBrowserEntry? =
        ((entries as? PagedFilesystemEntries)?.byKey(StoragePathIdentity.key(path))
            ?: if (entries is PagedFilesystemEntries) null else uniqueEntriesByPath[StoragePathIdentity.key(path)])?.takeIf { it.path == path }

    fun canSelect(path: String, isDirectory: Boolean): Boolean {
        val selectedTarget = target ?: return false
        if (projectionIncomplete || !listingCurrent || volumeVerificationPending || (catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(path)) || (folderOnly && !isDirectory) || (isDirectory && !selectedTarget.allowCurrentFolder)) return false
        if (StoragePickerPolicy.selectionIssue(selectedTarget, path, boundary, storageCatalog) != null) return false
        return if (isDirectory) path == currentPath && canUseCurrentFolder else
            uniqueEntry(path)?.kind == FilesystemEntryKind.File
    }
}
