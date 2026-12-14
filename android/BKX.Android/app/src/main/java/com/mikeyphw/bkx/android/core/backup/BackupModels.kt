package com.mikeyphw.bkx.android.core.backup

import com.mikeyphw.bkx.android.core.files.AndroidPathPolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection
import com.mikeyphw.bkx.android.core.files.ProviderStagedItem
import com.mikeyphw.bkx.android.core.files.UserSelectionKind
import com.mikeyphw.bkx.android.core.files.PersistedUriGrantRecord

import com.mikeyphw.bkx.android.core.files.ContentUriPathPolicy

const val MAX_BACKUP_SOURCES = 128

private const val MIN_SPLIT_SIZE_BYTES = 1024L * 1024L

enum class BackupSourceKind { Filesystem, Chroot }

data class BackupSourceSelection(
    val sourceId: String,
    val label: String,
    val stagedPath: String? = null,
    val originalUri: String? = null,
    val kind: BackupSourceKind = BackupSourceKind.Filesystem,
    val chrootName: String? = null,
    val providerKind: UserSelectionKind? = null,
    val providerGrant: PersistedUriGrantRecord? = null,
    val stagingLeaseId: String? = null,
    val stagingExpiresAt: Long? = null,
    val providerStream: com.mikeyphw.bkx.android.core.files.ProviderStreamSelection? = null,
    val providerBytes: Long? = null,
) {
    init {
        require(sourceId.isNotBlank()) { "Backup source id must not be blank." }
        require(label.isNotBlank()) { "Backup source label must not be blank." }
        require(providerBytes == null || providerBytes in 0..com.mikeyphw.bkx.android.core.files.MAX_PROVIDER_STAGED_BYTES)
        require(providerStream == null || providerBytes == providerStream.ref.size)
        when (kind) {
            BackupSourceKind.Filesystem -> {
                require((!stagedPath.isNullOrBlank()) != (providerStream != null)) { "Select a path or one provider document." }
                require(providerStream == null || (providerStream.uri == originalUri && providerStream.grant == providerGrant && providerKind == UserSelectionKind.Document && stagingLeaseId == null))
                require(chrootName == null) { "Filesystem backup source must not carry a chroot name." }
                stagedPath?.let(ContentUriPathPolicy::requireNotContentUriPath)
                require(providerGrant == null || (providerGrant.uri == originalUri && providerGrant.kind == providerKind && providerGrant.read))
                require((stagingLeaseId == null) == (stagingExpiresAt == null))
                require(stagingLeaseId == null || (originalUri != null && providerKind != null && stagingLeaseId.isNotBlank() && requireNotNull(stagingExpiresAt) > 0))
                require(originalUri != null || (providerKind == null && providerGrant == null))
            }
            BackupSourceKind.Chroot -> {
                require(stagedPath == null && providerStream == null) { "Chroot backup source must not masquerade as a filesystem path." }
                require(originalUri == null && providerKind == null && providerGrant == null && stagingLeaseId == null) { "Chroot backup source must not carry a provider URI or staging lease." }
                require(!chrootName.isNullOrBlank()) { "Chroot backup source requires a chroot name." }
                require(sourceId == "chroot:$chrootName") { "Chroot backup source id must be derived from its chroot name." }
            }
        }
    }

    val filesystemPath: String? get() = stagedPath.takeIf { kind == BackupSourceKind.Filesystem }

    /** The user-selected origin and the engine-visible staging path are distinct. */
    val storageEndpoint: StorageEndpoint? get() = originalUri?.let {
        runCatching { if (providerKind == UserSelectionKind.Document) StorageEndpoint.SafDocument(it) else StorageEndpoint.SafTree(it) }.getOrNull()
    } ?: if (originalUri == null) engineEndpoint else null
    val engineEndpoint: StorageEndpoint? get() = filesystemPath?.let(AndroidPathPolicy::storageEndpoint)

    val identity: String get() = originalUri?.let { "provider:$it" } ?: filesystemPath?.let { "path:${AndroidPathPolicy.canonicalize(it)}" } ?: sourceId

    companion object {
        fun provider(item: ProviderStagedItem): BackupSourceSelection = BackupSourceSelection(
            sourceId = "provider:${item.leaseId}", label = item.displayName, stagedPath = item.stagedPath,
            originalUri = item.sourceUri, providerKind = item.kind, providerGrant = item.grant,
            stagingLeaseId = item.leaseId, stagingExpiresAt = item.leaseExpiresAtEpochMillis, providerBytes = item.bytesCopied,
        )

        fun streaming(item: com.mikeyphw.bkx.android.core.files.ProviderStreamSelection): BackupSourceSelection = BackupSourceSelection(
            sourceId = "provider:${item.ref.id}", label = item.ref.name, originalUri = item.uri, providerKind = UserSelectionKind.Document,
            providerGrant = item.grant, providerStream = item, providerBytes = item.ref.size,
        )

        fun chroot(name: String, label: String = name): BackupSourceSelection = BackupSourceSelection(
            sourceId = "chroot:$name",
            label = label,
            kind = BackupSourceKind.Chroot,
            chrootName = name,
        )
    }
}

data class BackupDestinationSelection(
    val destinationId: String,
    val label: String,
    val stagedDirectoryPath: String,
    val providerDestination: ProviderDestinationSelection? = null,
) {
    val storageEndpoint: StorageEndpoint? get() = providerDestination?.endpoint ?: AndroidPathPolicy.storageEndpoint(stagedDirectoryPath)
    init {
        require(destinationId.isNotBlank()) { "Backup destination id must not be blank." }
        require(label.isNotBlank()) { "Backup destination label must not be blank." }
        require(stagedDirectoryPath.isNotBlank()) { "Backup destination path must not be blank." }
        ContentUriPathPolicy.requireNotContentUriPath(stagedDirectoryPath)
        require(providerDestination == null || (providerDestination.stagingDirectory == stagedDirectoryPath && providerDestination.leaseId == destinationId))
    }
}

data class BackupFilterRules(
    val includePatterns: List<String> = emptyList(),
    val excludePatterns: List<String> = emptyList(),
    val includeHidden: Boolean = true,
    val followSymlinks: Boolean = false,
) {
    init {
        require(includePatterns.none { it.isBlank() }) { "Include filters must not contain blank patterns." }
        require(excludePatterns.none { it.isBlank() }) { "Exclude filters must not contain blank patterns." }
    }
}

enum class BackupCompression(val protocolValue: String, val requiredCapability: String) {
    None("none", "archive.compression.none"),
    Zstd("zstd", "archive.compression.zstd"),
    Gzip("gzip", "archive.compression.gzip"),
}

data class BackupSplitPolicy(
    val enabled: Boolean = false,
    val chunkSizeBytes: Long? = null,
) {
    init {
        if (enabled) {
            require(chunkSizeBytes != null && chunkSizeBytes >= MIN_SPLIT_SIZE_BYTES) {
                "Enabled split policy requires chunk size of at least $MIN_SPLIT_SIZE_BYTES bytes."
            }
        }
        if (!enabled) {
            require(chunkSizeBytes == null) { "Disabled split policy must not carry a chunk size." }
        }
    }
}

data class BackupVerificationPolicy(
    val verifyAfterCreate: Boolean = true,
    val expectedHashAlgorithm: String = "sha256",
) {
    init {
        if (verifyAfterCreate) {
            require(expectedHashAlgorithm.isNotBlank()) { "Verification hash algorithm must not be blank." }
        }
    }
}

data class BackupPlanDraft(
    val engine: BackupEngineKind = BackupEngineKind.Bakery,
    val repositoryId: String? = null,
    val source: BackupSourceSelection? = null,
    val destination: BackupDestinationSelection? = null,
    val archiveName: String = "",
    val filters: BackupFilterRules = BackupFilterRules(),
    val compression: BackupCompression = BackupCompression.Gzip,
    val split: BackupSplitPolicy = BackupSplitPolicy(),
    val verification: BackupVerificationPolicy = BackupVerificationPolicy(),
    val additionalSources: List<BackupSourceSelection> = emptyList(),
) {
    val sources: List<BackupSourceSelection> get() = listOfNotNull(source) + additionalSources
    val filesystemSources: List<String> get() = sources.mapNotNull { it.filesystemPath }

    fun addSources(items: List<BackupSourceSelection>): BackupPlanDraft {
        require(items.isNotEmpty() && items.all { it.kind == BackupSourceKind.Filesystem })
        val combined = sources.filter { it.kind == BackupSourceKind.Filesystem } + items
        require(combined.size <= MAX_BACKUP_SOURCES) { "Choose no more than $MAX_BACKUP_SOURCES sources." }
        require(combined.distinctBy { it.identity }.size == combined.size) { "A source was already selected." }
        return copy(source = combined.first(), additionalSources = combined.drop(1))
    }

    fun removeSource(identity: String): BackupPlanDraft {
        val remaining = sources.filterNot { it.identity == identity }
        return copy(source = remaining.firstOrNull(), additionalSources = remaining.drop(1))
    }

    fun validationIssues(): List<BackupPlanIssue> = buildList {
        if (source == null) add(BackupPlanIssue.MissingSource)
        if (sources.size > MAX_BACKUP_SOURCES || sources.distinctBy { it.identity }.size != sources.size ||
            (sources.size > 1 && sources.any { it.kind == BackupSourceKind.Chroot }) ||
            sources.sumOf { it.providerBytes ?: 0L } > com.mikeyphw.bkx.android.core.files.MAX_PROVIDER_STAGED_BYTES) add(BackupPlanIssue.InvalidSourceSet)
        if (sources.any { it.providerStream != null } && engine != BackupEngineKind.Bakery) add(BackupPlanIssue.ProviderStreamRequiresBakery)
        if (engine == BackupEngineKind.Bakery && destination == null) add(BackupPlanIssue.MissingDestination)
        if (engine == BackupEngineKind.Restic && repositoryId.isNullOrBlank()) add(BackupPlanIssue.MissingRepository)
        if (source?.kind == BackupSourceKind.Chroot && engine != BackupEngineKind.Chrootctl) add(BackupPlanIssue.ChrootRequiresNativeExport)
        if (engine == BackupEngineKind.Chrootctl && source?.kind != BackupSourceKind.Chroot) add(BackupPlanIssue.ChrootctlRequiresChrootSource)
        if (engine == BackupEngineKind.Chrootctl && destination == null) add(BackupPlanIssue.MissingDestination)
        if (engine == BackupEngineKind.Bakery && destination != null && filesystemSources.any { AndroidPathPolicy.canonicalize(it) == AndroidPathPolicy.canonicalize(destination.stagedDirectoryPath) }) add(BackupPlanIssue.SourceEqualsDestination)
        if (engine == BackupEngineKind.Bakery && archiveName.isNotBlank() && normalizedArchiveName() == null) add(BackupPlanIssue.InvalidArchiveName)
        if (destination?.providerDestination != null && engine != BackupEngineKind.Bakery) add(BackupPlanIssue.ProviderDestinationRequiresBakery)
        if (destination?.providerDestination != null && split.enabled) add(BackupPlanIssue.ProviderDestinationSplitUnsupported)
        if (filters.followSymlinks) add(BackupPlanIssue.FollowSymlinksUnsupported)
    }

    fun requireValid() {
        val issues = validationIssues()
        require(issues.isEmpty()) { issues.joinToString { it.message } }
    }

    fun fingerprint(): String = listOf(
        engine.wireValue,
        repositoryId.orEmpty(),
        source?.sourceId.orEmpty(),
        source?.kind?.name.orEmpty(),
        source?.stagedPath.orEmpty(),
        source?.chrootName.orEmpty(),
        // Length-prefix every field: URI, source order, grant and lease changes invalidate a preview.
        sources.joinToString("") { item ->
            listOf(item.sourceId, item.label, item.kind.name, item.filesystemPath.orEmpty(), item.chrootName.orEmpty(),
                item.originalUri.orEmpty(), item.providerKind?.name.orEmpty(), item.providerGrant?.state?.name.orEmpty(),
                item.stagingLeaseId.orEmpty(), item.stagingExpiresAt?.toString().orEmpty(), item.providerStream?.ref?.id.orEmpty(), item.providerBytes?.toString().orEmpty()).joinToString("") { "${it.length}:$it" }
        },
        destination?.destinationId.orEmpty(),
        destination?.stagedDirectoryPath.orEmpty(),
        destination?.providerDestination?.uri?.let { "${it.length}:$it" }.orEmpty(),
        normalizedArchiveName() ?: archiveName.trim(),
        filters.includePatterns.joinToString("\u001f"),
        filters.excludePatterns.joinToString("\u001f"),
        filters.includeHidden.toString(),
        filters.followSymlinks.toString(),
        compression.protocolValue,
        split.enabled.toString(),
        split.chunkSizeBytes?.toString().orEmpty(),
        verification.verifyAfterCreate.toString(),
        verification.expectedHashAlgorithm,
    ).joinToString("\u001e")

    companion object {
        fun fromCliIntent(intent: BackupCliIntent): BackupPlanDraft = BackupPlanDraft(
            source = BackupSourceSelection(
                sourceId = "cli-source",
                label = intent.sourcePath.substringAfterLast('/').ifBlank { intent.sourcePath },
                stagedPath = intent.sourcePath,
            ),
            destination = BackupDestinationSelection(
                destinationId = "cli-destination",
                label = intent.destinationPath.substringAfterLast('/').ifBlank { intent.destinationPath },
                stagedDirectoryPath = intent.destinationPath,
            ),
            archiveName = intent.archiveName.orEmpty(),
            filters = BackupFilterRules(
                includePatterns = intent.includePatterns,
                excludePatterns = intent.excludePatterns,
                includeHidden = intent.includeHidden,
                followSymlinks = intent.followSymlinks,
            ),
            compression = intent.compression,
            split = BackupSplitPolicy(
                enabled = intent.splitChunkSizeBytes != null,
                chunkSizeBytes = intent.splitChunkSizeBytes,
            ),
            verification = BackupVerificationPolicy(verifyAfterCreate = intent.verifyAfterCreate),
        )
    }
}

fun BackupPlanDraft.normalizedArchiveName(): String? {
    val trimmed = archiveName.trim()
    if (trimmed.isEmpty()) return null
    val withoutExtension = if (trimmed.endsWith(".bakery", ignoreCase = true)) {
        trimmed.dropLast(".bakery".length).trim()
    } else {
        trimmed
    }
    if (withoutExtension.isEmpty() || withoutExtension == "." || withoutExtension == "..") return null
    if ('/' in withoutExtension || '\\' in withoutExtension || '\u0000' in withoutExtension) return null
    return withoutExtension
}

data class BackupCliIntent(
    val sourcePath: String,
    val destinationPath: String,
    val archiveName: String? = null,
    val includePatterns: List<String> = emptyList(),
    val excludePatterns: List<String> = emptyList(),
    val includeHidden: Boolean = true,
    val followSymlinks: Boolean = false,
    val compression: BackupCompression = BackupCompression.Gzip,
    val splitChunkSizeBytes: Long? = null,
    val verifyAfterCreate: Boolean = true,
)

sealed interface BackupPlanIssue {
    val code: String
    val message: String

    data object ProviderStreamRequiresBakery : BackupPlanIssue {
        override val code = "provider_stream_requires_bakery"
        override val message = "Stage provider documents before switching to this engine."
    }

    data object InvalidSourceSet : BackupPlanIssue {
        override val code = "invalid_source_set"
        override val message = "Select distinct filesystem sources, or one chroot, up to $MAX_BACKUP_SOURCES sources."
    }

    data object MissingSource : BackupPlanIssue {
        override val code: String = "missing_source"
        override val message: String = "Choose a backup source before planning."
    }

    data object ChrootRequiresNativeExport : BackupPlanIssue {
        override val code = "chroot_requires_native_export"
        override val message = "Chroot sources must use chrootctl native export."
    }

    data object ChrootctlRequiresChrootSource : BackupPlanIssue {
        override val code = "chrootctl_requires_chroot_source"
        override val message = "chrootctl native export requires a chroot source."
    }

    data object MissingRepository : BackupPlanIssue {
        override val code = "missing_repository"
        override val message = "Choose a Restic repository before planning."
    }

    data object ProviderDestinationRequiresBakery : BackupPlanIssue {
        override val code = "provider_destination_requires_bakery"
        override val message = "Android provider destinations currently support Bakery archive backups only."
    }

    data object ProviderDestinationSplitUnsupported : BackupPlanIssue {
        override val code = "provider_destination_split_unsupported"
        override val message = "Choose an unsplit archive for Android provider destinations. Provider multipart restore is not yet supported."
    }

    data object MissingDestination : BackupPlanIssue {
        override val code: String = "missing_destination"
        override val message: String = "Choose a backup destination before planning."
    }

    data object SourceEqualsDestination : BackupPlanIssue {
        override val code: String = "source_equals_destination"
        override val message: String = "Source and destination must not resolve to the same staged path."
    }

    data object InvalidArchiveName : BackupPlanIssue {
        override val code: String = "invalid_archive_name"
        override val message: String = "Backup name must be a single file name without path separators."
    }

    data object FollowSymlinksUnsupported : BackupPlanIssue {
        override val code: String = "follow_symlinks_unsupported"
        override val message: String = "BKX Android skips symbolic links for safe root backups; following links is not supported."
    }
}

enum class BackupWarningSeverity { Info, Warning, Blocker }

data class BackupPlanWarning(
    val code: String,
    val message: String,
    val severity: BackupWarningSeverity = BackupWarningSeverity.Warning,
)

data class BackupVerificationExpectation(
    val code: String,
    val message: String,
    val requiredBeforeSuccess: Boolean = true,
)

data class BackupPlanPreview(
    val requestId: String,
    val planToken: String,
    val draftFingerprint: String,
    val filesTotal: Long? = null,
    val bytesTotal: Long? = null,
    val warnings: List<BackupPlanWarning> = emptyList(),
    val verificationExpectations: List<BackupVerificationExpectation> = emptyList(),
) {
    val isExecutable: Boolean = warnings.none { it.severity == BackupWarningSeverity.Blocker }
}

data class BackupPlanningUiState(
    val draft: BackupPlanDraft = BackupPlanDraft(),
    val validationIssues: List<BackupPlanIssue> = draft.validationIssues(),
    val planRequestId: String? = null,
    val preview: BackupPlanPreview? = null,
) {
    val canRequestPlan: Boolean = validationIssues.isEmpty()
    val canCreateBackup: Boolean = preview != null && preview.isExecutable && preview.draftFingerprint == draft.fingerprint()

    companion object {
        fun withPreview(draft: BackupPlanDraft, preview: BackupPlanPreview): BackupPlanningUiState = BackupPlanningUiState(
            draft = draft,
            validationIssues = draft.validationIssues(),
            planRequestId = preview.requestId,
            preview = preview,
        )
    }
}
