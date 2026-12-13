package com.mikeyphw.bkx.android.core.files

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A selected SAF tree and a distinct, one-use app-private output directory. */
data class ProviderDestinationSelection(
    val uri: String,
    val label: String,
    val grant: PersistedUriGrantRecord,
    val leaseId: String,
    val stagingDirectory: String,
) {
    init {
        require(isProviderTreeRoot(uri)) { "Choose a provider folder." }
        require(label.isNotBlank() && grant.uri == uri && grant.kind == UserSelectionKind.Tree)
        require(grant.read && grant.write && grant.state == UriGrantState.Active)
        require(Regex("export-[0-9a-f]{32}").matches(leaseId))
        require(File(stagingDirectory).isAbsolute && File(stagingDirectory).name == leaseId)
    }
    val endpoint get() = StorageEndpoint.SafTree(uri)
}

/** No URI is treated as a filesystem path. Only the Android owner implements this port. */
interface ProviderDestinationPort {
    suspend fun select(uri: String, persistable: Boolean): ProviderDestinationSelection
    fun ready(selection: ProviderDestinationSelection): Boolean
    fun claim(selection: ProviderDestinationSelection): Boolean
    fun discard(selection: ProviderDestinationSelection): Boolean
    fun release(selection: ProviderDestinationSelection): Boolean
    suspend fun publish(
        selection: ProviderDestinationSelection,
        archivePath: String,
        logicalSha256: String,
        checkpoint: () -> Unit,
        commit: () -> Unit,
    ): ProviderPublicationResult
}

internal data class ProviderOutputNode(
    val uri: String,
    val name: String,
    val directory: Boolean,
    val canCreate: Boolean = false,
    val canWrite: Boolean = false,
    val canRename: Boolean = false,
    val canDelete: Boolean = false,
)

/** Operations are restricted to direct children of the explicitly chosen tree. */
internal interface ProviderOutputTransport {
    fun requireGrant()
    fun children(parent: ProviderOutputNode): List<ProviderOutputNode>
    fun create(parent: ProviderOutputNode, name: String, directory: Boolean): ProviderOutputNode
    fun rename(node: ProviderOutputNode, name: String): ProviderOutputNode
    fun delete(node: ProviderOutputNode): Boolean
    fun openWrite(node: ProviderOutputNode): OutputStream
    fun openRead(node: ProviderOutputNode): InputStream
}

data class ProviderPublishedPart(val uri: String, val name: String, val size: Long, val sha256: String)
data class ProviderPublicationResult(val folderUri: String, val folderName: String, val parts: List<ProviderPublishedPart>, val logicalSha256: String)

class ProviderPublicationException(message: String, cause: Throwable? = null, val cleanupComplete: Boolean = true) : IllegalStateException(message, cause)
class ProviderPublicationCancelled : IllegalStateException("Provider publication cancelled.")

private val outputHash = Regex("[0-9a-f]{64}")
private fun validOutputName(name: String): Boolean = name.isNotBlank() && name.length <= 240 &&
    name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

private fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }

private data class LocalOutputPart(val file: File, val size: Long, val sha256: String)

/** Read exact sequential archive parts, rejecting unrelated or substituted stage objects. */
private fun inventoryOutput(stage: File, path: String, expected: String, checkpoint: () -> Unit): List<LocalOutputPart> {
    require(outputHash.matches(expected)) { "The engine did not provide an exact SHA-256." }
    val root = stage.absoluteFile
    check(root.canonicalFile == root && root.isDirectory) { "Output staging is unavailable." }
    val base = File(path)
    check(base.isAbsolute && base.canonicalFile == base && base.parentFile == root && base.name.endsWith(".bakery") && validOutputName(base.name)) {
        "Engine archive is not inside the selected private staging directory."
    }
    val files = checkNotNull(root.listFiles()) { "Cannot enumerate completed archive." }
    check(files.size in 1..4096) { "Invalid number of archive parts." }
    val logical = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    val ordered = files.indices.map { index ->
        val name = if (index == 0) base.name else base.name + ".part" + (index + 1).toString().padStart(3, '0')
        val file = files.singleOrNull { it.name == name } ?: error("Archive part set is incomplete or contains unrelated files.")
        check(file.canonicalFile == file.absoluteFile && file.isFile && file.parentFile == root && validOutputName(name)) { "Invalid archive part." }
        val size = file.length()
        check(size > 0 && size <= MAX_PROVIDER_STAGED_BYTES - bytes) { "Completed archive exceeds the provider staging limit." }
        bytes += size
        val partDigest = MessageDigest.getInstance("SHA-256")
        var observed = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count == -1) break
                check(count > 0 && count.toLong() <= size - observed) { "Archive part changed during verification." }
                observed += count
                partDigest.update(buffer, 0, count)
                logical.update(buffer, 0, count)
            }
        }
        check(observed == size) { "Archive part size changed." }
        LocalOutputPart(file, size, partDigest.hex())
    }
    check(logical.hex() == expected) { "Completed archive does not match the engine checksum." }
    return ordered
}

/**
 * Publication never overwrites an existing provider object. All bytes are verified in a
 * fresh incomplete folder before renaming it, and again through the returned final URIs.
 * DocumentsProvider does not promise an atomic rename: report verified publication only.
 */
internal class ProviderArchivePublisher(private val transport: ProviderOutputTransport) {
    fun publish(
        root: ProviderOutputNode,
        stage: File,
        archivePath: String,
        logicalSha256: String,
        transaction: String,
        checkpoint: () -> Unit = {},
        commit: () -> Unit = {},
    ): ProviderPublicationResult {
        require(Regex("[0-9a-f]{32}").matches(transaction))
        require(root.directory && root.canCreate) { "Provider folder does not allow creating children." }
        val parts = inventoryOutput(stage, archivePath, logicalSha256, checkpoint)
        val finalName = "BKX-$transaction"
        val pendingName = ".bkx-incomplete-$transaction"
        fun guard() { checkpoint(); transport.requireGrant() }
        fun observe(node: ProviderOutputNode): List<ProviderOutputNode> {
            transport.requireGrant()
            val rows = transport.children(node)
            check(rows.size <= 100_000 && rows.distinctBy { it.uri }.size == rows.size) { "Provider returned an invalid directory listing." }
            return rows
        }
        fun listing(node: ProviderOutputNode): List<ProviderOutputNode> { checkpoint(); return observe(node) }
        val baseline = listing(root)
        val oldIds = baseline.map { it.uri }.toSet() + root.uri
        check(baseline.none { it.name == finalName || it.name == pendingName }) { "Backup publication name already exists." }
        var owned: ProviderOutputNode? = null
        val ownedChildren = mutableMapOf<String, String>()
        var pendingCreation = false
        var ownershipUncertain = false
        try {
            guard()
            pendingCreation = true
            val folder = transport.create(root, pendingName, directory = true)
            // A provider may return an existing object's URI. Never delete or write that object.
            check(folder.uri !in oldIds) { "Provider returned an existing destination identity." }
            val pendingRows = observe(root)
            check(pendingRows.count { it.name == pendingName } == 1 && pendingRows.count { it.uri == folder.uri && it.name == pendingName && it.directory } == 1) { "New provider folder identity could not be established." }
            owned = folder
            pendingCreation = false
            check(folder.directory && folder.name == pendingName && folder.canCreate && folder.canRename && folder.canDelete) {
                "Provider does not support verified folder creation, rename and cleanup."
            }
            check(listing(folder).isEmpty()) { "Provider returned a non-empty new folder." }
            for (part in parts) {
                guard()
                val previous = listing(folder)
                check(previous.none { it.name == part.file.name }) { "Archive name already exists in provider folder." }
                val child = transport.create(folder, part.file.name, directory = false)
                check(child.uri !in oldIds && child.uri != folder.uri && previous.none { it.uri == child.uri }) { "Provider returned a reused document identity." }
                check(observe(folder).count { it.uri == child.uri && it.name == part.file.name && !it.directory } == 1 &&
                    !child.directory && child.name == part.file.name && child.canWrite) { "Provider could not create the exact archive document." }
                ownedChildren[child.uri] = child.name
                guard()
                val copied = part.file.inputStream().use { input ->
                    transport.openWrite(child).use { output -> copyBoundedProviderStream(input, output, part.size, checkpoint = ::guard) }
                }
                check(copied.bytes == part.size && copied.sha256 == part.sha256) { "Archive changed while copying to the provider." }
            }
            verifyFolder(folder, parts, ::listing, ::guard, oldIds + folder.uri)
            check(listing(root).none { it.name == finalName }) { "Provider publication name was taken while copying." }
            guard()
            ownershipUncertain = true
            val final = transport.rename(folder, finalName)
            val finalRows = observe(root)
            check(final.uri !in oldIds && finalRows.count { it.name == finalName } == 1 && finalRows.count { it.uri == final.uri && it.name == finalName && it.directory } == 1 &&
                finalRows.none { it.name == pendingName }) { "Renamed provider folder identity could not be verified." }
            owned = final
            ownershipUncertain = false
            check(final.name == finalName && final.directory && final.canDelete) { "Provider changed the publication name or cleanup capability." }
            val verified = verifyFolder(final, parts, ::listing, ::guard, oldIds + final.uri)
            guard()
            // The cancellation owner serializes this boundary with cancel requests.
            commit()
            return ProviderPublicationResult(final.uri, finalName, verified, logicalSha256)
        } catch (error: Throwable) {
            // Roll back only the independently identified object created by this transaction.
            // A lost grant or uncertain rename is an explicit cleanup failure, never a replay.
            val ownedFolder = owned
            val removed = if (ownedFolder == null) !pendingCreation else runCatching {
                transport.requireGrant()
                val current = transport.children(root).singleOrNull { it.uri == ownedFolder.uri && it.name == ownedFolder.name }
                current != null && transport.children(current).all { !it.directory && ownedChildren[it.uri] == it.name } && transport.delete(current) && transport.children(root).none { it.uri == current.uri || it.name == pendingName || it.name == finalName }
            }.getOrDefault(false)
            val clean = removed && !ownershipUncertain
            if (error is ProviderPublicationCancelled && clean) throw error
            val detail = if (clean) "No completed provider backup was retained." else "Provider cleanup could not be proven. Inspect $pendingName and $finalName; do not retry blindly."
            throw ProviderPublicationException("${error.message ?: "Provider publication failed."} $detail", error, clean)
        }
    }

    private fun verify(node: ProviderOutputNode, part: LocalOutputPart, checkpoint: () -> Unit) {
        checkpoint()
        val copied = transport.openRead(node).use { input ->
            copyBoundedProviderStream(input, object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun write(b: ByteArray, off: Int, len: Int) = Unit
            }, part.size, checkpoint = checkpoint)
        }
        check(copied.bytes == part.size && copied.sha256 == part.sha256) { "Provider destination verification failed for ${part.file.name}." }
    }

    private fun verifyFolder(folder: ProviderOutputNode, parts: List<LocalOutputPart>, listing: (ProviderOutputNode) -> List<ProviderOutputNode>, checkpoint: () -> Unit, excludedUris: Set<String>): List<ProviderPublishedPart> {
        val rows = listing(folder)
        check(rows.size == parts.size && rows.map { it.name }.toSet() == parts.map { it.file.name }.toSet()) { "Provider archive roster differs from the verified staged archive." }
        return parts.map { part ->
            val child = rows.single { it.name == part.file.name }
            check(!child.directory && child.uri !in excludedUris) { "Provider archive document changed type or identity." }
            verify(child, part, checkpoint)
            ProviderPublishedPart(child.uri, child.name, part.size, part.sha256)
        }
    }
}
