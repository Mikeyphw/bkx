package com.mikeyphw.bkx.android.core.files

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

object ProviderDestinationBehaviorCases {
    private val transaction = "a".repeat(32)
    private val finalName = "BKX-$transaction"
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private class Tree : ProviderOutputTransport {
        val root = ProviderOutputNode("root", "Drive", true, canCreate = true)
        val nodes = mutableMapOf<String, ProviderOutputNode>()
        val parents = mutableMapOf<String, String>()
        val data = mutableMapOf<String, ByteArray>()
        var next = 0
        var writable = true
        var corrupt = false
        var corruptAfterRename = false
        var loseGrantAfterWrite = false
        var failRename = false
        var alias: ProviderOutputNode? = null
        var injectForeign = false
        var creates = 0
        var deletes = 0
        var reads = 0
        override fun requireGrant() { check(writable) { "Grant lost" } }
        override fun children(parent: ProviderOutputNode): List<ProviderOutputNode> = nodes.values.filter { parents[it.uri] == parent.uri }
        override fun create(parent: ProviderOutputNode, name: String, directory: Boolean): ProviderOutputNode {
            creates++
            alias?.let { return it }
            val id = "node-${next++}"
            val item = ProviderOutputNode(id, name, directory, canCreate = directory, canWrite = !directory, canRename = true, canDelete = true)
            nodes[id] = item; parents[id] = parent.uri
            return item
        }
        override fun rename(node: ProviderOutputNode, name: String): ProviderOutputNode {
            if (failRename) error("Rename refused")
            val updated = node.copy(name = name)
            nodes[node.uri] = updated
            if (corruptAfterRename) data.keys.toList().forEach { data[it] = byteArrayOf(1) }
            return updated
        }
        override fun delete(node: ProviderOutputNode): Boolean {
            deletes++
            fun remove(id: String) {
                parents.filterValues { it == id }.keys.toList().forEach(::remove)
                nodes.remove(id); parents.remove(id); data.remove(id)
            }
            remove(node.uri)
            return true
        }
        override fun openWrite(node: ProviderOutputNode) = object : ByteArrayOutputStream() {
            override fun close() {
                data[node.uri] = if (corrupt) byteArrayOf(1) else toByteArray()
                if (loseGrantAfterWrite) writable = false
                if (injectForeign) {
                    val extra = ProviderOutputNode("foreign", "foreign.txt", false)
                    nodes[extra.uri] = extra; parents[extra.uri] = parents.getValue(node.uri)
                }
            }
        }
        override fun openRead(node: ProviderOutputNode): java.io.InputStream {
            reads++
            return data.getValue(node.uri).inputStream()
        }
    }
    private fun fixture(block: (File, File, ByteArray) -> Unit) {
        val dir = Files.createTempDirectory("bkx-output-test").toFile().canonicalFile
        try {
            val payload = "archive content".toByteArray()
            val file = dir.resolve("test.bakery").apply { writeBytes(payload) }
            block(dir, file, payload)
        } finally { dir.deleteRecursively() }
    }
    private fun publish(tree: Tree, dir: File, file: File, digest: String, checkpoint: () -> Unit = {}) =
        ProviderArchivePublisher(tree).publish(tree.root, dir, file.path, digest, transaction, checkpoint)

    fun verifiedPublication() = fixture { dir, file, payload ->
        val tree = Tree()
        val result = publish(tree, dir, file, hash(payload))
        check(result.folderName == finalName && result.logicalSha256 == hash(payload))
        check(result.parts.single().sha256 == hash(payload) && result.parts.single().size == payload.size.toLong())
        check(tree.reads == 2 && tree.children(tree.root).single().name == finalName)
        check(tree.data.getValue(result.parts.single().uri).contentEquals(payload))
    }
    fun splitPublication() = fixture { dir, file, payload ->
        val tail = "second part".toByteArray()
        dir.resolve(file.name + ".part002").writeBytes(tail)
        val tree = Tree()
        val result = publish(tree, dir, file, hash(payload + tail))
        check(result.parts.map { it.name } == listOf(file.name, file.name + ".part002"))
        check(result.parts.map { it.sha256 } == listOf(hash(payload), hash(tail)) && tree.reads == 4)
    }
    fun localPreflight() = fixture { dir, file, payload ->
        val tree = Tree()
        check(runCatching { publish(tree, dir, file, "0".repeat(64)) }.isFailure && tree.creates == 0)
        dir.resolve(file.name + ".part003").writeText("gap")
        check(runCatching { publish(tree, dir, file, hash(payload)) }.isFailure && tree.creates == 0)
        dir.resolve(file.name + ".part003").delete()
        Files.createSymbolicLink(dir.resolve(file.name + ".part002").toPath(), file.toPath())
        check(runCatching { publish(tree, dir, file, hash(payload + payload)) }.isFailure && tree.creates == 0)
    }
    fun noOverwrite() = fixture { dir, file, payload ->
        val tree = Tree()
        val existing = tree.create(tree.root, finalName, true)
        check(runCatching { publish(tree, dir, file, hash(payload)) }.isFailure && tree.deletes == 0 && tree.nodes[existing.uri] == existing)
        val another = Tree()
        val prior = another.create(another.root, "Existing", true)
        another.alias = prior
        val failure = runCatching { publish(another, dir, file, hash(payload)) }.exceptionOrNull()
        check(failure is ProviderPublicationException && !failure.cleanupComplete && another.deletes == 0 && another.nodes[prior.uri] == prior)
    }
    fun verificationAndRollback() = fixture { dir, file, payload ->
        for (postRename in listOf(false, true)) {
            val tree = Tree().apply { corrupt = !postRename; corruptAfterRename = postRename }
            val failure = runCatching { publish(tree, dir, file, hash(payload)) }.exceptionOrNull()
            check(failure is ProviderPublicationException && failure.cleanupComplete && tree.nodes.isEmpty() && tree.deletes == 1)
        }
        val foreign = Tree().apply { injectForeign = true }
        val foreignFailure = runCatching { publish(foreign, dir, file, hash(payload)) }.exceptionOrNull()
        check(foreignFailure is ProviderPublicationException && !foreignFailure.cleanupComplete && foreign.deletes == 0 && foreign.nodes.containsKey("foreign"))
        val denied = Tree().apply { loseGrantAfterWrite = true }
        val failure = runCatching { publish(denied, dir, file, hash(payload)) }.exceptionOrNull()
        check(failure is ProviderPublicationException && !failure.cleanupComplete && denied.deletes == 0)
        val rename = Tree().apply { failRename = true }
        val refused = runCatching { publish(rename, dir, file, hash(payload)) }.exceptionOrNull()
        check(refused is ProviderPublicationException && !refused.cleanupComplete && rename.nodes.isEmpty())
    }
    fun cancellation() = fixture { dir, file, payload ->
        val tree = Tree()
        val failure = runCatching { publish(tree, dir, file, hash(payload)) { if (tree.creates >= 2) throw ProviderPublicationCancelled() } }.exceptionOrNull()
        check(failure is ProviderPublicationCancelled && tree.nodes.isEmpty() && tree.deletes == 1)
        val final = Tree()
        val commitFailure = runCatching { ProviderArchivePublisher(final).publish(final.root, dir, file.path, hash(payload), transaction, commit = { throw ProviderPublicationCancelled() }) }.exceptionOrNull()
        check(commitFailure is ProviderPublicationCancelled && final.nodes.isEmpty() && final.deletes == 1)
    }
    fun grantAndPicker() {
        val uri = "content://documents/tree/USB%3A"
        val grant = PersistedUriGrantRecord(uri, UserSelectionKind.Tree, true, true, UriGrantState.Active, 1)
        val id = "export-$transaction"
        check(ProviderDestinationSelection(uri, "Drive", grant, id, "/private/$id").endpoint == StorageEndpoint.SafTree(uri))
        check(runCatching { ProviderDestinationSelection(uri, "Drive", grant.copy(write = false), id, "/private/$id") }.isFailure)
        check(runCatching { ProviderDestinationSelection(uri, "Drive", grant.copy(uri = "content://documents/tree/other"), id, "/private/$id") }.isFailure)
        check(StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.BackupArchiveDestination, PickerProviderKind.Tree, uri))
        check(!StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.BackupDestination, PickerProviderKind.Tree, uri))
    }
    fun durableRecovery() = fixture { dir, file, payload ->
        val journalDir = Files.createTempDirectory("bkx-provider-recovery-test").toFile().canonicalFile
        val uri = "content://documents/tree/USB%3A"
        try {
            val tree = Tree()
            val syncs = mutableListOf<File>()
            val store = ProviderRecoveryStore(journalDir) { syncs += it }
            val phases = mutableListOf<ProviderRecoveryPhase>()
            val result = ProviderArchivePublisher(tree).publish(tree.root, dir, file.path, hash(payload), transaction, record = { record ->
                phases += record.phase
                store.write(ProviderRecoveryEntry(uri, record))
            })
            check(phases == listOf(ProviderRecoveryPhase.Intent, ProviderRecoveryPhase.Pending, ProviderRecoveryPhase.ChildCreateIntent,
                ProviderRecoveryPhase.Pending, ProviderRecoveryPhase.RenameIntent, ProviderRecoveryPhase.Verified, ProviderRecoveryPhase.Committed))
            check(syncs.size == phases.size)
            val reopened = ProviderRecoveryStore(journalDir) { syncs += it }
            val entry = checkNotNull(reopened.read(transaction))
            check(entry.record.phase == ProviderRecoveryPhase.Committed && entry.record.folderUri == result.folderUri)
            check(reopened.pendingIds() == listOf(transaction))
            check(ProviderRecoveryCodec.decode(ProviderRecoveryCodec.encode(entry)) == entry)
            val bad = ProviderRecoveryCodec.encode(entry).apply { this[5] = (this[5].toInt() xor 1).toByte() }
            check(runCatching { ProviderRecoveryCodec.decode(bad) }.isFailure)
            val creates = tree.creates; val deletes = tree.deletes
            check(reconcileProviderPublication(tree, tree.root, entry.record) == ProviderRecoveryDisposition.CommittedVerified)
            check(reconcileProviderPublication(tree, tree.root, entry.record.copy(phase = ProviderRecoveryPhase.Verified)) == ProviderRecoveryDisposition.VerifiedUncommitted)
            check(reconcileProviderPublication(tree, tree.root, entry.record.copy(phase = ProviderRecoveryPhase.RenameIntent)) == ProviderRecoveryDisposition.PendingReview)
            check(reconcileProviderPublication(tree, tree.root.copy(uri = "replaced-root"), entry.record) == ProviderRecoveryDisposition.PendingReview)
            tree.writable = false
            check(reconcileProviderPublication(tree, tree.root, entry.record) == ProviderRecoveryDisposition.PendingReview)
            tree.writable = true
            tree.data[result.parts.single().uri] = ByteArray(payload.size) { 9 }
            check(reconcileProviderPublication(tree, tree.root, entry.record) == ProviderRecoveryDisposition.PendingReview)
            check(tree.creates == creates && tree.deletes == deletes)
            check(runCatching { reopened.write(entry.copy(record = entry.record.copy(phase = ProviderRecoveryPhase.Intent))) }.isFailure)
            reopened.acknowledge(transaction)
            check(reopened.pendingIds().isEmpty() && journalDir.resolve("$transaction.receipt").isFile)
            check(runCatching { reopened.write(entry.copy(record = entry.record.copy(phase = ProviderRecoveryPhase.Intent))) }.isFailure)
        } finally { journalDir.deleteRecursively() }
    }
    fun retainOnCommitJournalFailure() = fixture { dir, file, payload ->
        val tree = Tree()
        var prior: ProviderRecoveryRecord? = null
        val failure = runCatching {
            ProviderArchivePublisher(tree).publish(tree.root, dir, file.path, hash(payload), transaction, record = { record ->
                if (record.phase == ProviderRecoveryPhase.Committed) error("simulated journal failure after commit callback")
                prior = record
            })
        }.exceptionOrNull()
        check(failure is ProviderPublicationException && !failure.cleanupComplete)
        check(prior?.phase == ProviderRecoveryPhase.Verified && tree.deletes == 0 && tree.children(tree.root).single().name == finalName)
        check(reconcileProviderPublication(tree, tree.root, checkNotNull(prior)) == ProviderRecoveryDisposition.VerifiedUncommitted)
        val detached = Tree().apply { loseGrantAfterWrite = true }
        var interrupted: ProviderRecoveryRecord? = null
        val denied = runCatching { ProviderArchivePublisher(detached).publish(detached.root, dir, file.path, hash(payload), transaction, record = { interrupted = it }) }.exceptionOrNull()
        check(denied is ProviderPublicationException && !denied.cleanupComplete && detached.deletes == 0)
        check(interrupted?.phase == ProviderRecoveryPhase.Pending)
        check(reconcileProviderPublication(detached, detached.root, checkNotNull(interrupted)) == ProviderRecoveryDisposition.PendingReview)
    }
    fun refuseUnsyncedIntent() = fixture { dir, file, payload ->
        val journalDir = Files.createTempDirectory("bkx-provider-failed-sync").toFile().canonicalFile
        try {
            val tree = Tree()
            val uri = "content://documents/tree/USB%3A"
            val store = ProviderRecoveryStore(journalDir) { error("Directory synchronization failed") }
            val result = runCatching {
                ProviderArchivePublisher(tree).publish(tree.root, dir, file.path, hash(payload), transaction, record = { record ->
                    store.write(ProviderRecoveryEntry(uri, record))
                })
            }
            check(result.isFailure && tree.creates == 0 && tree.deletes == 0)
            // The atomic journal rename may already be visible. Retain the
            // intent for review; never treat it as a successful provider write.
            val observed = ProviderRecoveryStore(journalDir) {}.read(transaction)
            check(observed?.record?.phase == ProviderRecoveryPhase.Intent)
            check(reconcileProviderPublication(tree, tree.root, checkNotNull(observed).record) == ProviderRecoveryDisposition.PendingReview)
        } finally { journalDir.deleteRecursively() }
    }
    @JvmStatic fun main(args: Array<String>) {
        ProviderSourceBehaviorCases.main(args)
        verifiedPublication(); splitPublication(); localPreflight(); noOverwrite(); verificationAndRollback(); cancellation(); grantAndPicker()
        println("STG04 provider destination behavior: 7 groups PASS")
        durableRecovery(); retainOnCommitJournalFailure(); refuseUnsyncedIntent()
        println("STG11 provider recovery behavior: 3 groups PASS")
    }
}
