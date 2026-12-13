package com.mikeyphw.bkx.android.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.mikeyphw.bkx.android.core.files.PersistedUriGrantRecord
import com.mikeyphw.bkx.android.core.files.ProviderArchivePublisher
import com.mikeyphw.bkx.android.core.files.ProviderDestinationPort
import com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection
import com.mikeyphw.bkx.android.core.files.ProviderOutputNode
import com.mikeyphw.bkx.android.core.files.ProviderOutputTransport
import com.mikeyphw.bkx.android.core.files.ProviderPublicationResult
import com.mikeyphw.bkx.android.core.files.SafGrantRequest
import com.mikeyphw.bkx.android.core.files.UriGrantState
import com.mikeyphw.bkx.android.core.files.UserSelectionKind
import com.mikeyphw.bkx.android.core.files.isProviderTreeRoot
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** App-process owned output leases; the engine receives only an existing private directory. */
class AndroidProviderDestinationManager(context: Context) : ProviderDestinationPort {
    private val app = context.applicationContext ?: context
    private val resolver = app.contentResolver
    private val stagingRoot = File(app.cacheDir, "bkx/provider-staging")
    private val access = AndroidSafFileAccessAdapter(app)
    private data class Lease(val selection: ProviderDestinationSelection, val claimed: Boolean = false)
    private val leases = ConcurrentHashMap<String, Lease>()

    private fun grant(uri: String): PersistedUriGrantRecord? = resolver.persistedUriPermissions.firstOrNull {
        it.uri.toString() == uri && it.isReadPermission && it.isWritePermission
    }?.let { PersistedUriGrantRecord(uri, UserSelectionKind.Tree, true, true, UriGrantState.Active, it.persistedTime) }

    override suspend fun select(uri: String, persistable: Boolean): ProviderDestinationSelection {
        var selected: ProviderDestinationSelection? = null
        try {
            return withContext(Dispatchers.IO) {
                require(isProviderTreeRoot(uri)) { "Choose an Android provider folder." }
                if (grant(uri) == null && persistable) access.persistGrant(SafGrantRequest(uri, UserSelectionKind.Tree, read = true, write = true, persistedAtEpochMillis = System.currentTimeMillis()))
                val permission = checkNotNull(grant(uri)) { "Android did not retain read and write access. Choose a writable provider folder again." }
                val transport = AndroidTreeTransport(uri)
                val folder = transport.root()
                check(folder.directory && folder.canCreate) { "This provider folder does not support document creation." }
                transport.children(folder) // Actual read/list proof before a destination is accepted.
                check(stagingRoot.isDirectory || stagingRoot.mkdirs()) { "Cannot create private output staging." }
                val canonical = stagingRoot.canonicalFile
                val id = "export-" + UUID.randomUUID().toString().replace("-", "")
                val stage = File(canonical, id)
                check(stage.mkdir()) { "Cannot allocate private output staging." }
                val selection = try {
                    check(stage.canonicalFile == stage) { "Output staging identity changed." }
                    ProviderDestinationSelection(uri, folder.name.ifBlank { "Provider folder" }, permission, id, stage.path).also {
                        check(leases.putIfAbsent(id, Lease(it)) == null) { "Output lease collision." }
                    }
                } catch (error: Throwable) {
                    if (stage.canonicalFile == stage && !stage.delete()) error.addSuppressed(IllegalStateException("Could not discard unregistered staging directory."))
                    throw error
                }
                selected = selection
                selection
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                selected?.let { if (!discard(it)) error.addSuppressed(IllegalStateException("Could not discard unused output lease.")) }
            }
            throw error
        }
    }

    private fun validDirectory(selection: ProviderDestinationSelection): File? = runCatching {
        val dir = File(selection.stagingDirectory)
        dir.takeIf { it == it.canonicalFile && it.parentFile == stagingRoot.canonicalFile && it.name == selection.leaseId && it.isDirectory }
    }.getOrNull()

    @Synchronized
    override fun ready(selection: ProviderDestinationSelection): Boolean = runCatching {
        leases[selection.leaseId] == Lease(selection) && grant(selection.uri) != null && validDirectory(selection)?.list()?.isEmpty() == true
    }.getOrDefault(false)

    @Synchronized
    override fun claim(selection: ProviderDestinationSelection): Boolean = ready(selection) && leases.replace(selection.leaseId, Lease(selection), Lease(selection, true))

    @Synchronized
    override fun discard(selection: ProviderDestinationSelection): Boolean = remove(selection, false)
    @Synchronized
    override fun release(selection: ProviderDestinationSelection): Boolean = remove(selection, true)

    private fun remove(selection: ProviderDestinationSelection, claimed: Boolean): Boolean {
        val current = leases[selection.leaseId] ?: return true
        if (current != Lease(selection, claimed)) return false
        val dir = validDirectory(selection) ?: return false
        if (!dir.deleteRecursively()) return false
        return leases.remove(selection.leaseId, current)
    }

    override suspend fun publish(selection: ProviderDestinationSelection, archivePath: String, logicalSha256: String, checkpoint: () -> Unit, commit: () -> Unit): ProviderPublicationResult = withContext(Dispatchers.IO) {
        check(leases[selection.leaseId] == Lease(selection, true)) { "Output lease is not owned by this operation." }
        val stage = checkNotNull(validDirectory(selection)) { "Output staging lease was lost." }
        val transport = AndroidTreeTransport(selection.uri)
        ProviderArchivePublisher(transport).publish(transport.root(), stage, archivePath, logicalSha256, selection.leaseId.removePrefix("export-"), checkpoint, commit)
    }

    private inner class AndroidTreeTransport(private val rawTree: String) : ProviderOutputTransport {
        private val tree = rawTree.toUri()
        private val rootId = DocumentsContract.getTreeDocumentId(tree)
        private val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        private val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS)

        override fun requireGrant() { check(grant(rawTree) != null) { "Provider read/write permission was lost." } }
        private fun scoped(uri: Uri): Uri {
            require(uri.authority == tree.authority && DocumentsContract.isDocumentUri(app, uri)) { "Provider returned an out-of-scope document URI." }
            val canonical = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(uri))
            require(uri == canonical || uri == DocumentsContract.buildDocumentUri(tree.authority.orEmpty(), DocumentsContract.getDocumentId(uri))) { "Provider returned a mismatched tree URI." }
            return canonical
        }
        private fun uri(node: ProviderOutputNode): Uri = scoped(node.uri.toUri())
        private fun node(id: String, name: String, mime: String, flags: Int): ProviderOutputNode = ProviderOutputNode(
            DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), name, mime == DocumentsContract.Document.MIME_TYPE_DIR,
            canCreate = flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE != 0,
            canWrite = flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE != 0,
            canRename = flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0,
            canDelete = flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE != 0,
        )
        private fun query(document: Uri): ProviderOutputNode {
            requireGrant()
            val exact = scoped(document)
            return checkNotNull(resolver.query(exact, columns, null, null, null)) { "Provider did not expose document metadata." }.use { cursor ->
                check(cursor.moveToFirst()) { "Provider document disappeared." }
                val item = node(cursor.getString(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(), cursor.getInt(3))
                check(item.uri == exact.toString() && !cursor.moveToNext()) { "Provider returned mismatched document metadata." }
                item
            }
        }
        fun root() = query(rootUri)
        override fun children(parent: ProviderOutputNode): List<ProviderOutputNode> {
            requireGrant()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(uri(parent)))
            return checkNotNull(resolver.query(children, columns, null, null, null)) { "Provider directory listing failed." }.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        check(size < 100_000) { "Provider directory exceeds listing limit." }
                        add(node(cursor.getString(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(), cursor.getInt(3)))
                    }
                }
            }
        }
        override fun create(parent: ProviderOutputNode, name: String, directory: Boolean): ProviderOutputNode {
            requireGrant()
            val result = DocumentsContract.createDocument(resolver, uri(parent), if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream", name)
            return query(checkNotNull(result) { "Provider refused document creation." })
        }
        override fun rename(node: ProviderOutputNode, name: String): ProviderOutputNode {
            requireGrant()
            return query(checkNotNull(DocumentsContract.renameDocument(resolver, uri(node), name)) { "Provider refused publication rename." })
        }
        override fun delete(node: ProviderOutputNode): Boolean {
            requireGrant()
            return DocumentsContract.deleteDocument(resolver, uri(node))
        }
        override fun openWrite(node: ProviderOutputNode): OutputStream {
            requireGrant()
            return checkNotNull(resolver.openOutputStream(uri(node), "w")) { "Provider did not expose a writable stream." }
        }
        override fun openRead(node: ProviderOutputNode): InputStream {
            requireGrant()
            return checkNotNull(resolver.openInputStream(uri(node))) { "Provider did not expose a readable stream." }
        }
    }
}
