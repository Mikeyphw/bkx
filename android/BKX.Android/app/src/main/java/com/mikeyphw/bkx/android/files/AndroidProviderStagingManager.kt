package com.mikeyphw.bkx.android.files

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import com.mikeyphw.bkx.android.core.files.MAX_PROVIDER_STAGED_BYTES
import com.mikeyphw.bkx.android.core.files.PROVIDER_LEASE_MARKER
import com.mikeyphw.bkx.android.core.files.ProviderStreamCopy
import com.mikeyphw.bkx.android.core.files.copyBoundedProviderStream
import com.mikeyphw.bkx.android.core.files.providerLeaseDirectory
import com.mikeyphw.bkx.android.core.files.validProviderLease
import com.mikeyphw.bkx.android.core.files.ProviderReadSelection
import com.mikeyphw.bkx.android.core.files.PersistedUriGrantRecord
import com.mikeyphw.bkx.android.core.files.SafGrantRequest
import com.mikeyphw.bkx.android.core.files.UriGrantState
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.mikeyphw.bkx.android.core.files.isProviderTreeRoot
import androidx.core.net.toUri
import com.mikeyphw.bkx.android.core.files.ContentUriPathPolicy
import com.mikeyphw.bkx.android.core.files.ProviderStagedItem
import com.mikeyphw.bkx.android.core.files.ProviderStagingPort
import com.mikeyphw.bkx.android.core.files.UserSelectionKind
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Streams content:// resources into app-private cache paths for the exceptional
 * case where a provider (Drive, DocumentsProvider, etc.) has no real path.
 * Direct filesystem/root paths remain the primary BKX storage architecture.
 */
class AndroidProviderStagingManager(
    context: Context,
) : ProviderStagingPort {
    private val appContext = context.applicationContext ?: context
    private val resolver = appContext.contentResolver
    private val stagingRoot = File(appContext.cacheDir, "bkx/provider-staging")
    private val activeLeaseIds = ConcurrentHashMap.newKeySet<String>()
    private val safAccess = AndroidSafFileAccessAdapter(appContext)

    override fun hasPersistedReadGrant(uri: String): Boolean = runCatching {
        resolver.persistedUriPermissions.any { it.uri.toString() == uri && it.isReadPermission }
    }.getOrDefault(false)

    override fun hasPersistedBookmarkGrant(uri: String, write: Boolean): Boolean = runCatching {
        resolver.persistedUriPermissions.any { it.uri.toString() == uri && it.isReadPermission && (!write || it.isWritePermission) }
    }.getOrDefault(false)

    override fun reauthorizeBookmark(selection: ProviderReadSelection, write: Boolean): Boolean {
        require(selection.persistable && (!write || selection.kind == UserSelectionKind.Tree))
        val parsed = requireContentUri(selection.uri)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        check(appContext.checkUriPermission(parsed, Process.myPid(), Process.myUid(), flags) == PackageManager.PERMISSION_GRANTED) {
            "Required Android permission is missing."
        }
        if (!hasPersistedBookmarkGrant(selection.uri, write)) {
            safAccess.persistGrant(SafGrantRequest(selection.uri, selection.kind, read = true, write = write,
                persistedAtEpochMillis = System.currentTimeMillis()))
        }
        return hasPersistedBookmarkGrant(selection.uri, write)
    }

    private fun actualReadGrant(uri: String, kind: UserSelectionKind): PersistedUriGrantRecord? =
        resolver.persistedUriPermissions.firstOrNull { it.uri.toString() == uri && it.isReadPermission }?.let {
            PersistedUriGrantRecord(uri, kind, read = true, write = false, state = UriGrantState.Active, persistedAtEpochMillis = it.persistedTime)
        }

    override fun prepareReadSelection(selection: ProviderReadSelection): PersistedUriGrantRecord? {
        val parsed = requireContentUri(selection.uri)
        require(isProviderTreeRoot(selection.uri) == (selection.kind == UserSelectionKind.Tree)) { "Provider kind does not match selected URI." }
        actualReadGrant(selection.uri, selection.kind)?.let { return it }
        check(appContext.checkUriPermission(parsed, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            "Android read permission was not granted. Pick the content again."
        }
        // A provider may permit only a transient grant. Keep that distinction visible.
        if (selection.persistable) {
            try {
                safAccess.persistGrant(SafGrantRequest(selection.uri, selection.kind, read = true, write = false, persistedAtEpochMillis = System.currentTimeMillis()))
            } catch (_: SecurityException) {
                return null
            }
        }
        return actualReadGrant(selection.uri, selection.kind)
    }

    private val streaming = mutableMapOf<String, com.mikeyphw.bkx.android.core.files.ProviderStreamSelection>()

    override fun lookupStreamingDocument(id: String): com.mikeyphw.bkx.android.core.files.ProviderStreamSelection? = synchronized(streaming) {
        val item = streaming[id] ?: return@synchronized null
        if (item.expiresAt <= System.currentTimeMillis() || (item.grant != null && !hasPersistedReadGrant(item.uri))) {
            streaming.remove(id); return@synchronized null
        }
        if (appContext.checkUriPermission(requireContentUri(item.uri), Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED && !hasPersistedReadGrant(item.uri)) return@synchronized null
        item
    }
    override fun releaseStreamingDocument(id: String) { synchronized(streaming) { streaming.remove(id) } }

    override suspend fun inspectStreamingDocument(uri: String, maxBytes: Long): com.mikeyphw.bkx.android.core.files.ProviderStreamSelection? {
        require(maxBytes in 0..MAX_PROVIDER_STAGED_BYTES)
        var retainedId: String? = null
        try { return withContext(Dispatchers.IO) {
            val parsed = requireContentUri(uri)
            require(!isProviderTreeRoot(uri))
            val grant = prepareReadSelection(ProviderReadSelection(uri, UserSelectionKind.Document))
            check(resolver.getType(parsed) != DocumentsContract.Document.MIME_TYPE_DIR) { "Choose a document, not a directory." }
            val name = queryDisplayName(parsed).safeName("provider-file")
            val size = resolver.openFileDescriptor(parsed, "r")?.use { descriptor ->
                val info = android.system.Os.fstat(descriptor.fileDescriptor)
                if (!android.system.OsConstants.S_ISREG(info.st_mode) || info.st_size < 0) return@withContext null
                try { android.system.Os.lseek(descriptor.fileDescriptor, 0L, android.system.OsConstants.SEEK_CUR) }
                catch (e: android.system.ErrnoException) { if (e.errno == android.system.OsConstants.ESPIPE || e.errno == android.system.OsConstants.EINVAL) return@withContext null; throw e }
                info.st_size
            } ?: error("Provider did not expose a readable descriptor.")
            check(size <= maxBytes) { "Provider selection exceeds the remaining read budget." }
            coroutineContext.ensureActive()
            val id = java.util.UUID.randomUUID().toString().replace("-", "")
            val safeName = name
            if (safeName.toByteArray(Charsets.UTF_8).size > 255) return@withContext null
            val ref = com.mikeyphw.bkx.android.core.files.ProviderDocumentRef(id, safeName, size)
            val item = com.mikeyphw.bkx.android.core.files.ProviderStreamSelection(ref, uri, grant, System.currentTimeMillis() + STAGING_MAX_AGE_MS)
            synchronized(streaming) {
                streaming.entries.removeAll { it.value.expiresAt <= System.currentTimeMillis() }
                check(streaming.size < 128) { "Too many live provider selections; remove or reselect existing documents." }
                streaming[id] = item
                retainedId = id
            }
            item
        } } catch (error: Throwable) {
            retainedId?.let(::releaseStreamingDocument)
            throw error
        }
    }

    override fun validateStagedSource(leaseId: String, path: String, expiresAt: Long): Boolean =
        validProviderLease(stagingRoot, leaseId, path, expiresAt, System.currentTimeMillis())

    // Retain the lease identity outside withContext: prompt cancellation during dispatcher
    // return must not leak the staging directory after a successful copy.
    private suspend fun stage(block: suspend (onLease: (StagingLease) -> Unit) -> ProviderStagedItem): ProviderStagedItem {
        var lease: StagingLease? = null
        try {
            return withContext(Dispatchers.IO) { block { lease = it } }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                lease?.let { if (!releaseStagingLease(it.id)) error.addSuppressed(IllegalStateException("Could not release staging lease")) }
            }
            throw error
        }
    }

    override suspend fun stageDocument(uri: String, maxBytes: Long): ProviderStagedItem = stage { onLease ->
        require(maxBytes in 0..MAX_PROVIDER_STAGED_BYTES)
        val parsed = requireContentUri(uri)
        require(!isProviderTreeRoot(uri)) { "Choose a document, not a tree." }
        val grant = prepareReadSelection(ProviderReadSelection(uri, UserSelectionKind.Document))
        check(resolver.getType(parsed) != DocumentsContract.Document.MIME_TYPE_DIR) { "Choose a file, not a directory document." }
        val name = queryDisplayName(parsed).safeName("provider-file")
        val expectedSize = querySize(parsed)
        check(expectedSize == null || expectedSize <= maxBytes) { "Provider selection exceeds the remaining batch budget." }
        reserveCapacity(expectedSize ?: minOf(maxBytes, MIN_UNKNOWN_STREAM_RESERVE_BYTES))
        val lease = newRequestDirectory().also(onLease)
        val target = File(lease.directory, name)
        val copy = copyDocument(parsed, target, maxBytes)
        check(expectedSize == null || expectedSize == copy.bytes) { "Provider document size changed during staging." }
        ProviderStagedItem(
            sourceUri = uri,
            displayName = name,
            stagedPath = target.absolutePath,
            kind = UserSelectionKind.Document,
            filesCopied = 1,
            bytesCopied = copy.bytes,
            sha256 = copy.sha256,
            leaseId = lease.id,
            leaseExpiresAtEpochMillis = lease.expiresAtEpochMillis,
            grant = grant,
        )
    }

    override suspend fun stageTree(uri: String, maxBytes: Long): ProviderStagedItem = stage { onLease ->
        require(maxBytes in 0..MAX_PROVIDER_STAGED_BYTES)
        val treeUri = requireContentUri(uri)
        require(isProviderTreeRoot(uri)) { "Choose a provider tree." }
        val grant = prepareReadSelection(ProviderReadSelection(uri, UserSelectionKind.Tree))
        reserveCapacity(minOf(maxBytes, MIN_UNKNOWN_TREE_RESERVE_BYTES))
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocument = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        check(resolver.getType(rootDocument) == DocumentsContract.Document.MIME_TYPE_DIR) { "Provider tree root is not a directory." }
        val rootName = queryDisplayName(rootDocument).safeName("provider-folder")
        val lease = newRequestDirectory().also(onLease)
        val targetRoot = File(lease.directory, rootName).also { check(it.mkdirs()) { "Could not create provider staging folder." } }
        val totals = CopyTotals()
        copyTree(treeUri, treeId, targetRoot, totals, maxBytes, depth = 0)
        ProviderStagedItem(
            sourceUri = uri,
            displayName = rootName,
            stagedPath = targetRoot.absolutePath,
            kind = UserSelectionKind.Tree,
            filesCopied = totals.files,
            bytesCopied = totals.bytes,
            sha256 = null,
            leaseId = lease.id,
            leaseExpiresAtEpochMillis = lease.expiresAtEpochMillis,
            grant = grant,
        )
    }

    override fun releaseStagingLease(leaseId: String): Boolean {
        val id = leaseId.trim()
        val dir = providerLeaseDirectory(stagingRoot, id) ?: return false
        activeLeaseIds.remove(id)
        File(dir, PROVIDER_LEASE_MARKER).delete()
        return dir.deleteRecursively()
    }

    override fun isStagingLeaseActive(leaseId: String): Boolean {
        val id = leaseId.trim()
        val dir = providerLeaseDirectory(stagingRoot, id) ?: return false
        return runCatching { File(dir, PROVIDER_LEASE_MARKER).readText().toLong() > System.currentTimeMillis() }.getOrDefault(false)
    }

    private suspend fun copyTree(treeUri: Uri, documentId: String, destination: File, totals: CopyTotals, maxBytes: Long, depth: Int) {
        coroutineContext.ensureActive()
        check(depth <= MAX_TREE_DEPTH) { "Provider tree exceeds the BKX staging depth limit." }
        check(totals.visitedDirectories.add(documentId)) { "Provider tree contains a repeated directory identity." }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        ).use { cursor ->
            checkNotNull(cursor) { "Provider did not return a directory listing." }
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                coroutineContext.ensureActive()
                check(totals.entries < MAX_TREE_ENTRIES) { "Provider tree exceeds the BKX staging entry limit." }
                totals.entries += 1
                val childId = requireNotNull(cursor.getString(idIndex)) { "Provider child has no identity." }
                val childName = cursor.getString(nameIndex).safeName("item-${totals.entries}")
                val mime = requireNotNull(cursor.getString(mimeIndex)) { "Provider child has no MIME type." }
                val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                val childTarget = File(destination, childName)
                check(childTarget.canonicalPath.startsWith(destination.canonicalPath + File.separator)) {
                    "Provider child escaped the staging directory."
                }
                check(!childTarget.exists()) { "Provider names collide after safe-name normalization." }
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    check(childTarget.mkdir()) { "Could not create provider staging directory $childName." }
                    copyTree(treeUri, childId, childTarget, totals, maxBytes, depth + 1)
                } else {
                    val expected = querySize(childUri)
                    val remaining = maxBytes - totals.bytes
                    check(expected == null || expected <= remaining) { "Provider tree exceeds the staging size limit." }
                    val copied = copyDocument(childUri, childTarget, remaining)
                    check(expected == null || expected == copied.bytes) { "Provider child size changed during staging." }
                    totals.files += 1
                    totals.bytes += copied.bytes
                    check(totals.bytes <= maxBytes) { "Provider tree exceeds the staging size limit." }
                }
            }
        }
    }

    private suspend fun copyDocument(uri: Uri, target: File, maxBytes: Long): ProviderStreamCopy {
        check(target.parentFile?.isDirectory == true && target.createNewFile()) { "Could not exclusively create staged file." }
        val context = coroutineContext
        val input = resolver.openInputStream(uri) ?: error("Provider did not expose a readable stream.")
        return input.use { source ->
            FileOutputStream(target).use { output ->
                val copied = copyBoundedProviderStream(source, output, maxBytes, checkpoint = { context.ensureActive() }, beforeWrite = { count ->
                    checkStagingCapacity(count.toLong())
                })
                output.fd.sync()
                copied
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = resolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    ).use { cursor ->
        if (cursor != null && cursor.moveToFirst()) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) cursor.getString(index) else null
        } else null
    }

    private fun querySize(uri: Uri): Long? = resolver.query(
        uri,
        arrayOf(OpenableColumns.SIZE),
        null,
        null,
        null,
    ).use { cursor ->
        if (cursor != null && cursor.moveToFirst()) {
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index).takeIf { it >= 0L } else null
        } else null
    }

    private fun newRequestDirectory(): StagingLease {
        stagingRoot.mkdirs()
        pruneOldStaging()
        val id = "item-${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val expiresAt = System.currentTimeMillis() + STAGING_MAX_AGE_MS
        val dir = File(stagingRoot, id).also {
            check(it.mkdirs()) { "Could not create provider staging directory." }
        }
        try {
            File(dir, PROVIDER_LEASE_MARKER).writeText(expiresAt.toString())
        } catch (error: Throwable) {
            if (!dir.deleteRecursively()) error.addSuppressed(IllegalStateException("Could not remove incomplete staging lease"))
            throw error
        }
        activeLeaseIds += id
        return StagingLease(id, dir, expiresAt)
    }

    private fun pruneOldStaging() {
        val cutoff = System.currentTimeMillis() - STAGING_MAX_AGE_MS
        stagingRoot.listFiles().orEmpty()
            .filter { file ->
                providerLeaseDirectory(stagingRoot, file.name) != null && file.name !in activeLeaseIds && file.lastModified() in 1 until cutoff &&
                    File(file, PROVIDER_LEASE_MARKER).lastModified().let { markerTime -> markerTime == 0L || markerTime < cutoff }
            }
            .forEach { it.deleteRecursively() }
    }

    private fun checkStagingCapacity(nextBytes: Long) {
        check(StatFs(stagingRoot.absolutePath).availableBytes >= STAGING_HEADROOM_BYTES + nextBytes) {
            "Provider staging ran out of safe free space; import stopped."
        }
    }

    private fun reserveCapacity(requiredBytes: Long) {
        stagingRoot.mkdirs()
        val stat = StatFs(stagingRoot.absolutePath)
        check(requiredBytes in 0..MAX_PROVIDER_STAGED_BYTES) { "Provider selection exceeds the staging size limit." }
        val requiredWithHeadroom = requiredBytes + STAGING_HEADROOM_BYTES
        check(stat.availableBytes >= requiredWithHeadroom) {
            "Provider staging needs at least $requiredWithHeadroom bytes free, but only ${stat.availableBytes} bytes are available."
        }
    }

    private fun requireContentUri(raw: String): Uri {
        require(ContentUriPathPolicy.isContentUri(raw)) { "Provider staging accepts content:// URIs only." }
        return raw.toUri()
    }

    private fun String?.safeName(fallback: String): String {
        val candidate = this.orEmpty()
            .trim()
            .map { char ->
                if (char == '/' || char == '\\' || char.isISOControl()) '_' else char
            }
            .joinToString("")
            .trim('.', ' ')
        return candidate.take(MAX_NAME_CHARS).ifBlank { fallback }
    }

    private data class CopyTotals(var entries: Long = 0L, var files: Long = 0L, var bytes: Long = 0L, val visitedDirectories: MutableSet<String> = mutableSetOf())
    private data class StagingLease(val id: String, val directory: File, val expiresAtEpochMillis: Long)

    private companion object {
        const val MAX_TREE_DEPTH = 64
        const val MAX_TREE_ENTRIES = 100_000L
        const val MAX_NAME_CHARS = 180
        const val STAGING_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        const val STAGING_HEADROOM_BYTES = 32L * 1024L * 1024L
        const val MIN_UNKNOWN_STREAM_RESERVE_BYTES = 64L * 1024L * 1024L
        const val MIN_UNKNOWN_TREE_RESERVE_BYTES = 512L * 1024L * 1024L
    }
}
