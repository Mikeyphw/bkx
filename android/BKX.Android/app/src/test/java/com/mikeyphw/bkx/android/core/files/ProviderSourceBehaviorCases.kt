package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupEngineKind
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupPlanIssue
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES
import com.mikeyphw.bkx.android.root.RootExecutionPolicy
import com.mikeyphw.bkx.android.root.RootExecutionRequest
import com.mikeyphw.bkx.android.root.RootExecutionRoute
import com.mikeyphw.bkx.android.root.isOwnedProviderStagingPath
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import java.nio.file.Files

object ProviderSourceBehaviorCases {
    private val fileUri = "content://documents/tree/USB%3A/document/USB%3Afile.txt"
    private val treeUri = "content://documents/tree/USB%3A"
    private val native = BackupSourceSelection("native", "Folder", "/storage/emulated/0/folder")
    private fun provider(uri: String, kind: UserSelectionKind, id: String, grant: PersistedUriGrantRecord? = null) =
        BackupSourceSelection.provider(ProviderStagedItem(uri, id, "/private/staging/$id/$id", kind, 1, 5,
            leaseId = id, leaseExpiresAtEpochMillis = 1000, grant = grant))

    fun uriIdentity() {
        check(isProviderTreeRoot(treeUri))
        check(!isProviderTreeRoot(fileUri))
        check(!isProviderTreeRoot("content://documents/tree//a"))
        check(!isProviderTreeRoot("file:///tree/abc"))
        check(ProviderReadSelection(fileUri, UserSelectionKind.Document, true).persistable)
        check(ProviderReadSelection(treeUri, UserSelectionKind.Tree).kind == UserSelectionKind.Tree)
        check(runCatching { SafGrantRequest(treeUri, UserSelectionKind.Document, true, false, 1) }.isFailure)
        check(runCatching { SafGrantRequest(fileUri, UserSelectionKind.Tree, true, true, 1) }.isFailure)
        check(SafGrantRequest(treeUri, UserSelectionKind.Tree, true, true, 1).write)
        check(runCatching { provider(treeUri, UserSelectionKind.Document, "mismatch") }.isFailure)
        check(runCatching { provider(fileUri, UserSelectionKind.Tree, "mismatch") }.isFailure)
        check(runCatching { ProviderReadSelection(fileUri, UserSelectionKind.Tree) }.isFailure)
        check(runCatching { ProviderReadSelection(treeUri, UserSelectionKind.Document) }.isFailure)
        check(runCatching { ProviderReadSelection("file:///path", UserSelectionKind.Document) }.isFailure)
        check(StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.BackupSource, PickerProviderKind.Document, fileUri))
        check(!StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.BackupDestination, PickerProviderKind.Document, fileUri))
    }

    fun mixedDraft() {
        val retained = PersistedUriGrantRecord(fileUri, UserSelectionKind.Document, true, false, UriGrantState.Active, 100)
        val file = provider(fileUri, UserSelectionKind.Document, "file", retained)
        val tree = provider(treeUri, UserSelectionKind.Tree, "tree")
        val initial = BackupPlanDraft(source = native, destination = BackupDestinationSelection("out", "Backup", "/output"))
        val mixed = initial.addSources(listOf(file, tree))
        check(mixed.validationIssues().isEmpty())
        check(mixed.sources == listOf(native, file, tree))
        check(mixed.filesystemSources == listOf(native, file, tree).map { it.filesystemPath })
        check(mixed.fingerprint() != initial.fingerprint())
        check(mixed.removeSource(native.identity).source == file)
        check(mixed.removeSource(file.identity).sources == listOf(native, tree))
        check(mixed.copy(source = tree, additionalSources = listOf(native, file)).fingerprint() != mixed.fingerprint())
        check(mixed.copy(additionalSources = listOf(file.copy(stagingExpiresAt = 1001), tree)).fingerprint() != mixed.fingerprint())
        check(mixed.copy(additionalSources = listOf(file.copy(providerGrant = null), tree)).fingerprint() != mixed.fingerprint())
        check(runCatching { mixed.addSources(listOf(provider(fileUri, UserSelectionKind.Document, "again"))) }.isFailure)
        check(runCatching { mixed.addSources(listOf(native.copy(sourceId = "alias", stagedPath = "/storage/emulated/0/./folder"))) }.isFailure)
        check(runCatching { initial.addSources((1..MAX_BACKUP_SOURCES).map { native.copy(sourceId = "$it", stagedPath = "/src/$it") }) }.isFailure)
        check(mixed.copy(destination = BackupDestinationSelection("same", "same", tree.filesystemPath!!)).validationIssues().contains(BackupPlanIssue.SourceEqualsDestination))
        val chroot = BackupSourceSelection.chroot("debian")
        check(mixed.copy(source = chroot).validationIssues().contains(BackupPlanIssue.InvalidSourceSet))
        check(BackupPlanDraft(engine = BackupEngineKind.Chrootctl, source = chroot).addSources(listOf(file)).sources == listOf(file))
        check(file.storageEndpoint == StorageEndpoint.SafDocument(fileUri) && file.engineEndpoint != file.storageEndpoint)
        check(tree.storageEndpoint == StorageEndpoint.SafTree(treeUri))
        check(runCatching { provider(treeUri, UserSelectionKind.Tree, "wrong", retained) }.isFailure)
    }

    fun rootBoundary() {
        val temp = Files.createTempDirectory("bkx-stg03").toFile()
        try {
            val staging = temp.resolve("provider-staging").apply { mkdir() }
            val inside = staging.resolve("data").apply { writeText("fixture") }
            val outside = temp.resolve("external").apply { writeText("external") }
            val link = staging.resolve("link")
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            check(isOwnedProviderStagingPath(inside.path, staging.path))
            check(!isOwnedProviderStagingPath(staging.path, staging.path))
            check(!isOwnedProviderStagingPath(link.path, staging.path))
            check(!isOwnedProviderStagingPath(outside.path, staging.path))
            check(!isOwnedProviderStagingPath(staging.path + "/../external", staging.path))
            check(!isOwnedProviderStagingPath(inside.path, null))
            val request = RootExecutionRequest("backup.create", listOf(inside.path, "/data/data/another.app/private"), staging.path)
            check(RootExecutionPolicy.select(RootAccessMode.Disabled, false, request) == RootExecutionRoute.Blocked)
            check(RootExecutionPolicy.select(RootAccessMode.Preferred, true, request) == RootExecutionRoute.Root)
            check(RootExecutionPolicy.select(RootAccessMode.Preferred, true, request.copy(candidatePaths = listOf(inside.path))) == RootExecutionRoute.Local)
        } finally { temp.deleteRecursively() }
    }

    fun boundedStaging() {
        val content = "hello".toByteArray()
        val output = java.io.ByteArrayOutputStream()
        val copy = copyBoundedProviderStream(content.inputStream(), output, 5)
        check(copy.bytes == 5L && copy.sha256 == "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824" && output.toByteArray().contentEquals(content))
        val refused = java.io.ByteArrayOutputStream()
        check(runCatching { copyBoundedProviderStream(content.inputStream(), refused, 4) }.isFailure)
        check(refused.size() == 0)
        check(runCatching { copyBoundedProviderStream(content.inputStream(), refused, 5, beforeWrite = { error("No free space") }) }.isFailure)
        check(refused.size() == 0)
        check(runCatching { copyBoundedProviderStream(content.inputStream(), refused, 5, checkpoint = { throw java.util.concurrent.CancellationException() }) }.isFailure)
        check(refused.size() == 0)
        val stalled = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(buffer: ByteArray, off: Int, len: Int) = 0
        }
        check(runCatching { copyBoundedProviderStream(stalled, refused, 5) }.isFailure)
        val root = Files.createTempDirectory("bkx-lease").toFile()
        try {
            val id = "item-123-abcd"
            val dir = root.resolve(id).apply { mkdir() }
            val marker = dir.resolve(PROVIDER_LEASE_MARKER).apply { writeText("1000") }
            val file = dir.resolve("payload").apply { writeText("hello") }
            check(validProviderLease(root, id, file.path, 1000, 999))
            check(!validProviderLease(root, id, file.path, 1000, 1000))
            check(!validProviderLease(root, id, file.path, 1001, 999))
            check(!validProviderLease(root, id, marker.path, 1000, 999))
            val external = root.resolve("external").apply { writeText("not allowed") }
            val symlink = dir.resolve("symlink")
            Files.createSymbolicLink(symlink.toPath(), external.toPath())
            check(!validProviderLease(root, id, symlink.path, 1000, 999))
            val alias = root.resolve("item-123-ffff")
            Files.createSymbolicLink(alias.toPath(), dir.toPath())
            check(providerLeaseDirectory(root, alias.name) == null)
            check(!validProviderLease(root, id, alias.resolve(file.name).path, 1000, 999))
            check(!validProviderLease(root, id, dir.resolve("../$id/${file.name}").path, 1000, 999))
            check(!validProviderLease(root, id, dir.resolve("./${file.name}").path, 1000, 999))
            val aliasRoot = root.resolve("root-alias")
            Files.createSymbolicLink(aliasRoot.toPath(), root.toPath())
            try {
                check(validProviderLease(aliasRoot, id, aliasRoot.resolve("$id/${file.name}").path, 1000, 999))
                check(validProviderLease(aliasRoot, id, file.path, 1000, 999))
            } finally { Files.delete(aliasRoot.toPath()) }
            check(providerLeaseDirectory(root, "../other") == null)
            marker.delete()
            check(!validProviderLease(root, id, file.path, 1000, 999))
        } finally { root.deleteRecursively() }
    }

    @JvmStatic fun main(args: Array<String>) {
        StoragePickerBehaviorCases.main(args)
        uriIdentity(); mixedDraft(); rootBoundary(); boundedStaging()
        println("STG03 provider selection, mixed drafts, root boundary and bounded staging: PASS (4 groups)")
    }
}
