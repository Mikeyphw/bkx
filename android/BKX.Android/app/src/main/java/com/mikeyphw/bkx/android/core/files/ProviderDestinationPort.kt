package com.mikeyphw.bkx.android.core.files

import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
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
    val recoveryWarnings: List<String> = emptyList(),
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
    suspend fun recoverInterruptedPublications(): List<String> = emptyList()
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

/** Durable app-private journal: records intent before every ambiguous provider
 * mutation and records a committed result only after the cancellation owner
 * accepts it. A provider URI is never a filesystem path or a persistent mount ID.
 */
internal enum class ProviderRecoveryPhase { Intent, Pending, ChildCreateIntent, RenameIntent, Verified, Committed, RolledBack }
internal data class ProviderRecoveryPart(val name: String, val size: Long, val sha256: String, val uri: String? = null)
internal data class ProviderRecoveryRecord(
    val transaction: String,
    val rootUri: String,
    val logicalSha256: String,
    val phase: ProviderRecoveryPhase,
    val folderUri: String?,
    val parts: List<ProviderRecoveryPart>,
) {
    init {
        require(Regex("[0-9a-f]{32}").matches(transaction))
        require(rootUri.isNotBlank() && rootUri.length <= 8192 && outputHash.matches(logicalSha256))
        require(parts.size in 1..4096 && parts.map { it.name }.distinct().size == parts.size)
        var total = 0L
        parts.forEachIndexed { index, part ->
            val base = parts.first().name
            require(base.endsWith(".bakery") && validOutputName(part.name))
            require(part.name == if (index == 0) base else base + ".part" + (index + 1).toString().padStart(3, '0'))
            require(part.size > 0 && part.size <= MAX_PROVIDER_STAGED_BYTES - total && outputHash.matches(part.sha256))
            total += part.size
            require(part.uri == null || (part.uri.isNotBlank() && part.uri.length <= 8192 && part.uri != rootUri && part.uri != folderUri))
        }
        require(parts.mapNotNull { it.uri }.distinct().size == parts.count { it.uri != null })
        require(folderUri == null || (folderUri.isNotBlank() && folderUri.length <= 8192 && folderUri != rootUri))
        if (phase == ProviderRecoveryPhase.Verified || phase == ProviderRecoveryPhase.Committed) {
            require(folderUri != null && parts.all { it.uri != null })
        }
    }
}
internal data class ProviderRecoveryEntry(val treeUri: String, val record: ProviderRecoveryRecord) {
    init { require(isProviderTreeRoot(treeUri) && treeUri.length <= 8192) }
}

/** Exact, bounded, checksummed journal encoding. No object deserialization. */
internal object ProviderRecoveryCodec {
    const val MAX_RECORD = 8 * 1024 * 1024
    fun encode(entry: ProviderRecoveryEntry): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            val r = entry.record
            out.writeUTF("BKX-SAF-RECOVERY-1")
            out.writeUTF(entry.treeUri); out.writeUTF(r.transaction); out.writeUTF(r.rootUri)
            out.writeUTF(r.logicalSha256); out.writeUTF(r.phase.name); out.writeUTF(r.folderUri.orEmpty())
            out.writeInt(r.parts.size)
            for (p in r.parts) {
                out.writeUTF(p.name); out.writeLong(p.size); out.writeUTF(p.sha256); out.writeUTF(p.uri.orEmpty())
            }
        }
        val payload = bytes.toByteArray()
        require(payload.size <= MAX_RECORD - 32)
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }
    fun decode(bytes: ByteArray): ProviderRecoveryEntry {
        require(bytes.size in 33..MAX_RECORD)
        val payload = bytes.copyOfRange(0, bytes.size - 32)
        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), bytes.copyOfRange(payload.size, bytes.size))) { "Provider recovery journal checksum mismatch." }
        return DataInputStream(ByteArrayInputStream(payload)).use { input ->
            require(input.readUTF() == "BKX-SAF-RECOVERY-1")
            val tree = input.readUTF(); val id = input.readUTF(); val root = input.readUTF(); val hash = input.readUTF()
            val phase = ProviderRecoveryPhase.valueOf(input.readUTF()); val folder = input.readUTF().ifEmpty { null }
            val count = input.readInt(); require(count in 1..4096)
            val parts = List(count) { ProviderRecoveryPart(input.readUTF(), input.readLong(), input.readUTF(), input.readUTF().ifEmpty { null }) }
            require(input.read() == -1)
            ProviderRecoveryEntry(tree, ProviderRecoveryRecord(id, root, hash, phase, folder, parts))
        }
    }
}

/** Same-directory atomic replacement plus fsync. The Android caller supplies
 * directory fsync; host tests exercise the same journal bytes and replacement.
 * Records live outside disposable output staging and are never replayed. */
internal class ProviderRecoveryStore(private val directory: File, private val syncDirectory: (File) -> Unit) {
    private fun root(): File {
        val root = directory.absoluteFile
        check(root == root.canonicalFile)
        if (!root.isDirectory) {
            check(root.mkdirs() || root.isDirectory) { "Cannot create provider recovery storage." }
            syncDirectory(checkNotNull(root.parentFile))
        }
        return root
    }
    private fun path(id: String): File {
        require(Regex("[0-9a-f]{32}").matches(id))
        return File(root(), "$id.txn").also { check(it == it.canonicalFile) }
    }
    @Synchronized fun write(entry: ProviderRecoveryEntry) {
        val target = path(entry.record.transaction)
        check(!File(target.parentFile, "${entry.record.transaction}.receipt").exists()) { "Provider recovery transaction already resolved." }
        val previous = read(entry.record.transaction)
        check(previous == null || (previous.treeUri == entry.treeUri && previous.record.rootUri == entry.record.rootUri &&
            previous.record.logicalSha256 == entry.record.logicalSha256 && previous.record.parts.map { it.copy(uri = null) } == entry.record.parts.map { it.copy(uri = null) } &&
            previous.record.phase !in setOf(ProviderRecoveryPhase.Committed, ProviderRecoveryPhase.RolledBack))) { "Provider recovery transaction identity changed or was already terminal." }
        val from = previous?.record?.phase
        val allowed = when (from) {
            null -> setOf(ProviderRecoveryPhase.Intent)
            ProviderRecoveryPhase.Intent -> setOf(ProviderRecoveryPhase.Pending, ProviderRecoveryPhase.RolledBack)
            ProviderRecoveryPhase.Pending -> setOf(ProviderRecoveryPhase.ChildCreateIntent, ProviderRecoveryPhase.RenameIntent, ProviderRecoveryPhase.RolledBack)
            ProviderRecoveryPhase.ChildCreateIntent -> setOf(ProviderRecoveryPhase.Pending, ProviderRecoveryPhase.RolledBack)
            ProviderRecoveryPhase.RenameIntent -> setOf(ProviderRecoveryPhase.Verified, ProviderRecoveryPhase.RolledBack)
            ProviderRecoveryPhase.Verified -> setOf(ProviderRecoveryPhase.Committed, ProviderRecoveryPhase.RolledBack)
            else -> emptySet()
        }
        check(entry.record.phase in allowed) { "Invalid provider recovery phase transition." }
        val temporary = File.createTempFile(".provider-", ".tmp", target.parentFile)
        try {
            FileOutputStream(temporary).use { out -> out.write(ProviderRecoveryCodec.encode(entry)); out.fd.sync() }
            check(temporary.renameTo(target)) { "Cannot atomically retain provider recovery journal." }
            syncDirectory(checkNotNull(target.parentFile))
        } finally { temporary.delete() }
    }
    @Synchronized fun read(id: String): ProviderRecoveryEntry? {
        val target = path(id)
        if (!target.exists()) return null
        check(target.isFile && target.length() in 33L..ProviderRecoveryCodec.MAX_RECORD.toLong())
        return ProviderRecoveryCodec.decode(target.readBytes()).also { check(it.record.transaction == id) }
    }
    @Synchronized fun pendingIds(): List<String> = checkNotNull(root().list()).mapNotNull { name ->
        if (Regex("[0-9a-f]{32}\\.txn").matches(name)) name.removeSuffix(".txn") else null
    }.sorted()
    /** Only a proven terminal record can be moved out of the pending roster.
     * Keep the receipt, including evidence for a crash between cleanup and history commit. */
    @Synchronized fun acknowledge(id: String) {
        val target = path(id)
        val entry = checkNotNull(read(id))
        check(entry.record.phase in setOf(ProviderRecoveryPhase.Committed, ProviderRecoveryPhase.RolledBack))
        val receipt = File(target.parentFile, "$id.receipt")
        check(receipt == receipt.canonicalFile && !receipt.exists() && target.renameTo(receipt)) { "Cannot retain resolved provider recovery receipt." }
        syncDirectory(checkNotNull(target.parentFile))
    }
}

internal enum class ProviderRecoveryDisposition { CommittedVerified, RolledBack, VerifiedUncommitted, PendingReview }

/** Reopen exact final URIs and hashes, but do not mutate a provider after a
 * restart. DocumentsProvider may reuse identities after a media replacement;
 * never infer cleanup ownership or replay a creation/rename/delete from names.
 */
internal fun reconcileProviderPublication(transport: ProviderOutputTransport, root: ProviderOutputNode, record: ProviderRecoveryRecord): ProviderRecoveryDisposition {
    if (record.phase == ProviderRecoveryPhase.RolledBack) return ProviderRecoveryDisposition.RolledBack
    if (record.phase !in setOf(ProviderRecoveryPhase.Committed, ProviderRecoveryPhase.Verified)) return ProviderRecoveryDisposition.PendingReview
    return runCatching {
        transport.requireGrant()
        check(root.directory && root.uri == record.rootUri)
        val finalName = "BKX-${record.transaction}"
        val pendingName = ".bkx-incomplete-${record.transaction}"
        val rows = transport.children(root)
        check(rows.size <= 100_000 && rows.none { it.name == pendingName } && rows.count { it.name == finalName } == 1)
        val folder = rows.single { it.name == finalName }
        check(folder.directory && folder.uri == record.folderUri)
        val children = transport.children(folder)
        check(children.size == record.parts.size && children.map { it.uri }.distinct().size == children.size)
        val logical = MessageDigest.getInstance("SHA-256")
        for (part in record.parts) {
            transport.requireGrant()
            val child = children.single { it.uri == part.uri && it.name == part.name && !it.directory }
            val observed = transport.openRead(child).use { input ->
                copyBoundedProviderStream(input, object : OutputStream() {
                    override fun write(b: Int) { logical.update(b.toByte()) }
                    override fun write(b: ByteArray, off: Int, len: Int) { logical.update(b, off, len) }
                }, part.size, checkpoint = transport::requireGrant)
            }
            check(observed.bytes == part.size && observed.sha256 == part.sha256)
        }
        transport.requireGrant()
        check(logical.hex() == record.logicalSha256)
        // Recheck namespace and child identities after streaming all bytes.
        val after = transport.children(root)
        check(after.count { it.name == finalName && it.uri == folder.uri && it.directory } == 1 && after.count { it.name == finalName } == 1 && after.none { it.name == pendingName })
        check(transport.children(folder).map { Triple(it.uri, it.name, it.directory) }.toSet() == children.map { Triple(it.uri, it.name, it.directory) }.toSet())
        if (record.phase == ProviderRecoveryPhase.Committed) ProviderRecoveryDisposition.CommittedVerified else ProviderRecoveryDisposition.VerifiedUncommitted
    }.getOrDefault(ProviderRecoveryDisposition.PendingReview)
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
        record: (ProviderRecoveryRecord) -> Unit = {},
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
        var committed = false
        fun retain(phase: ProviderRecoveryPhase, verified: List<ProviderPublishedPart>? = null) {
            record(ProviderRecoveryRecord(transaction, root.uri, logicalSha256, phase, owned?.uri,
                parts.map { part -> ProviderRecoveryPart(part.file.name, part.size, part.sha256,
                    if (verified != null) verified.single { it.name == part.file.name }.uri else ownedChildren.entries.singleOrNull { it.value == part.file.name }?.key) }))
        }
        retain(ProviderRecoveryPhase.Intent)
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
            retain(ProviderRecoveryPhase.Pending)
            check(folder.directory && folder.name == pendingName && folder.canCreate && folder.canRename && folder.canDelete) {
                "Provider does not support verified folder creation, rename and cleanup."
            }
            check(listing(folder).isEmpty()) { "Provider returned a non-empty new folder." }
            for (part in parts) {
                guard()
                val previous = listing(folder)
                check(previous.none { it.name == part.file.name }) { "Archive name already exists in provider folder." }
                retain(ProviderRecoveryPhase.ChildCreateIntent)
                val child = transport.create(folder, part.file.name, directory = false)
                check(child.uri !in oldIds && child.uri != folder.uri && previous.none { it.uri == child.uri }) { "Provider returned a reused document identity." }
                check(observe(folder).count { it.uri == child.uri && it.name == part.file.name && !it.directory } == 1 &&
                    !child.directory && child.name == part.file.name && child.canWrite) { "Provider could not create the exact archive document." }
                ownedChildren[child.uri] = child.name
                retain(ProviderRecoveryPhase.Pending)
                guard()
                val copied = part.file.inputStream().use { input ->
                    transport.openWrite(child).use { output -> copyBoundedProviderStream(input, output, part.size, checkpoint = ::guard) }
                }
                check(copied.bytes == part.size && copied.sha256 == part.sha256) { "Archive changed while copying to the provider." }
            }
            verifyFolder(folder, parts, ::listing, ::guard, oldIds + folder.uri)
            check(listing(root).none { it.name == finalName }) { "Provider publication name was taken while copying." }
            guard()
            retain(ProviderRecoveryPhase.RenameIntent)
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
            retain(ProviderRecoveryPhase.Verified, verified)
            // The cancellation owner serializes this boundary with cancel requests.
            commit()
            committed = true
            retain(ProviderRecoveryPhase.Committed, verified)
            return ProviderPublicationResult(final.uri, finalName, verified, logicalSha256)
        } catch (error: Throwable) {
            if (committed) throw ProviderPublicationException("Provider commit was accepted but durable recovery recording failed; retain output and inspect the verified publication.", error, false)
            // Roll back only the independently identified object created by this transaction.
            // A lost grant or uncertain rename is an explicit cleanup failure, never a replay.
            val ownedFolder = owned
            val removed = if (ownedFolder == null) !pendingCreation else runCatching {
                transport.requireGrant()
                val current = transport.children(root).singleOrNull { it.uri == ownedFolder.uri && it.name == ownedFolder.name }
                current != null && transport.children(current).all { !it.directory && ownedChildren[it.uri] == it.name } && transport.delete(current) && transport.children(root).none { it.uri == current.uri || it.name == pendingName || it.name == finalName }
            }.getOrDefault(false)
            val clean = removed && !ownershipUncertain && runCatching { retain(ProviderRecoveryPhase.RolledBack); true }.getOrDefault(false)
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
