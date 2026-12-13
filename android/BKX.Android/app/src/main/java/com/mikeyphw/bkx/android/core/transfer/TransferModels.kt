package com.mikeyphw.bkx.android.core.transfer

import com.mikeyphw.bkx.android.core.files.AndroidPathPolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint

import com.mikeyphw.bkx.android.core.bridge.BridgeError
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.files.ContentUriPathPolicy

private val RCLONE_REMOTE_LOCATION_REGEX = Regex("^rclone://[A-Za-z0-9._-]+(?:/[^?#\\u0000]*)?$", RegexOption.IGNORE_CASE)
private val SAFE_RELATIVE_PATH_REGEX = Regex("^(?!/)(?![A-Za-z]:)(?!.*\\u0000)(?!.*\\\\)(?!.*(?:^|/)\\.{1,2}(?:/|$))\\S(?:.*\\S)?/?$")

enum class TransferMode(val protocolValue: String, val displayName: String) {
    Push("push", "Send"),
    Pull("pull", "Receive"),
    Sync("sync", "Mirror"),
}

data class TransferEndpoint(
    val endpointId: String,
    val label: String,
    val location: String,
    val isRemote: Boolean = location.startsWith("rclone://", ignoreCase = true),
) {
    val storageEndpoint: StorageEndpoint? get() = AndroidPathPolicy.storageEndpoint(location)
    init {
        require(endpointId.isNotBlank()) { "Transfer endpoint id must not be blank." }
        require(label.isNotBlank()) { "Transfer endpoint label must not be blank." }
        require(location.isNotBlank()) { "Transfer endpoint location must not be blank." }
        val rcloneLocation = location.startsWith("rclone://", ignoreCase = true)
        require(isRemote == rcloneLocation) { "Remote transfer endpoints must use rclone:// locations and the remote flag must match the location." }
        if (isRemote) require(RCLONE_REMOTE_LOCATION_REGEX.matches(location)) { "Remote transfer location must be a credential-free rclone://remote/path URI." }
        ContentUriPathPolicy.requireNotContentUriPath(location)
    }
}

enum class TransferFilePolicy(val protocolValue: String) {
    Preserve("preserve"),
    Skip("skip"),
    Block("block"),
}

data class TransferTopologyDraft(
    val mode: TransferMode = TransferMode.Push,
    val sources: List<TransferEndpoint> = emptyList(),
    val destination: TransferEndpoint? = null,
    val verifyAfterTransfer: Boolean = true,
    val checksum: String? = null,
    val overwriteExisting: Boolean = false,
    val deleteExtraneousOnSync: Boolean = false,
    val syncDeleteLimit: Int = 1000,
    val symlinkPolicy: TransferFilePolicy = TransferFilePolicy.Block,
    val specialFilePolicy: TransferFilePolicy = TransferFilePolicy.Block,
) {
    fun validationIssues(): List<TransferValidationIssue> = buildList {
        if (sources.isEmpty()) add(TransferValidationIssue.MissingSource)
        if (destination == null) add(TransferValidationIssue.MissingDestination)
        if (mode == TransferMode.Sync && sources.size != 1) add(TransferValidationIssue.InvalidTopology("Sync requires exactly one source."))
        if (mode == TransferMode.Sync && !deleteExtraneousOnSync) add(TransferValidationIssue.InvalidTopology("Sync mirrors the source and requires explicit approval to delete destination-only files."))
        if (mode == TransferMode.Sync && syncDeleteLimit !in 1..100_000) add(TransferValidationIssue.InvalidTopology("Sync delete ceiling must be between 1 and 100000."))
        if (mode != TransferMode.Sync && syncDeleteLimit != 1000) add(TransferValidationIssue.InvalidTopology("Sync delete ceiling only applies to Mirror transfers."))
        if (mode == TransferMode.Push && sources.any { it.isRemote }) add(TransferValidationIssue.InvalidTopology("Push sources must be staged local paths."))
        if (mode == TransferMode.Pull && destination?.isRemote == true) add(TransferValidationIssue.InvalidTopology("Pull destination must be a staged local path."))
        if (checksum != null && checksum.isBlank()) add(TransferValidationIssue.InvalidTopology("Checksum must not be blank when provided."))
        if (destination != null) {
            sources.forEach { source ->
                if (source.location == destination.location) {
                    add(TransferValidationIssue.OverlappingPaths("Transfer destination must not equal a source path."))
                }
            }
        }
    }

    fun requireValid() {
        val issues = validationIssues()
        require(issues.isEmpty()) { issues.joinToString { it.message } }
    }

    fun fingerprint(): String = listOf(
        mode.protocolValue,
        sources.joinToString("\u001F") { "${it.endpointId}:${it.location}:${it.isRemote}" },
        destination?.endpointId.orEmpty(),
        destination?.location.orEmpty(),
        verifyAfterTransfer.toString(),
        checksum.orEmpty(),
        overwriteExisting.toString(),
        deleteExtraneousOnSync.toString(),
        syncDeleteLimit.toString(),
        symlinkPolicy.protocolValue,
        specialFilePolicy.protocolValue,
    ).joinToString("\u001E").stableToken()
}

sealed interface TransferValidationIssue {
    val code: String
    val message: String

    data object MissingSource : TransferValidationIssue {
        override val code = "transfer_source_missing"
        override val message = "Select at least one transfer source."
    }

    data object MissingDestination : TransferValidationIssue {
        override val code = "transfer_destination_missing"
        override val message = "Select a transfer destination."
    }

    data class InvalidTopology(override val message: String) : TransferValidationIssue {
        override val code = "transfer_topology_invalid"
    }

    data class OverlappingPaths(override val message: String) : TransferValidationIssue {
        override val code = "transfer_overlap_blocked"
    }
}

data class TransferMappingSummary(
    val sourceLabel: String,
    val destinationLabel: String,
    val relativePath: String,
    val action: TransferMappingAction,
) {
    init {
        require(sourceLabel.isNotBlank()) { "Transfer mapping source label must not be blank." }
        require(destinationLabel.isNotBlank()) { "Transfer mapping destination label must not be blank." }
        require(SAFE_RELATIVE_PATH_REGEX.matches(relativePath)) { "Transfer mapping path must be relative and safe: $relativePath" }
    }
}

enum class TransferMappingAction { Create, Update, Skip, Delete }

data class TransferCollisionSummary(
    val collisions: List<String> = emptyList(),
    val overlaps: List<String> = emptyList(),
    val symlinkPolicy: TransferFilePolicy = TransferFilePolicy.Block,
    val specialFilePolicy: TransferFilePolicy = TransferFilePolicy.Block,
) {
    init {
        require(collisions.none { it.isBlank() }) { "Transfer collision summaries must not be blank." }
        require(overlaps.none { it.isBlank() }) { "Transfer overlap summaries must not be blank." }
    }

    val hasBlockingCollisions: Boolean = collisions.isNotEmpty() || overlaps.isNotEmpty()
}

data class TransferVerificationPlan(
    val enabled: Boolean = true,
    val checksum: String? = null,
    val expectedEvidence: List<String> = if (enabled) listOf("BKX verification result") else emptyList(),
) {
    init {
        require(checksum == null || checksum.isNotBlank()) { "Transfer checksum must not be blank." }
        require(expectedEvidence.none { it.isBlank() }) { "Transfer verification evidence entries must not be blank." }
    }
}

data class TransferPreviewSummary(
    val requestId: String,
    val planToken: String = "",
    val draftFingerprint: String,
    val topologyLabel: String,
    val mappings: List<TransferMappingSummary>,
    val collisionSummary: TransferCollisionSummary,
    val verificationPlan: TransferVerificationPlan,
    val warnings: List<String> = emptyList(),
) {
    init {
        require(requestId.isNotBlank()) { "Transfer preview request id must not be blank." }
        require(planToken.isBlank() || planToken.length in 32..128) { "Transfer preview plan token must be a stable artifact digest." }
        require(draftFingerprint.isNotBlank()) { "Transfer preview draft fingerprint must not be blank." }
        require(topologyLabel.isNotBlank()) { "Transfer topology label must not be blank." }
        require(warnings.none { it.isBlank() }) { "Transfer preview warnings must not be blank." }
    }

    val isExecutable: Boolean = planToken.isNotBlank() && !collisionSummary.hasBlockingCollisions
}

sealed interface TransferResultUiState {
    data object NotStarted : TransferResultUiState
    data class Succeeded(val summary: String) : TransferResultUiState
    data class PartialFailure(val errors: List<BridgeError>, val summary: String) : TransferResultUiState
    data class VerificationFailed(val errors: List<BridgeError>, val summary: String) : TransferResultUiState
    data class Failed(val errors: List<BridgeError>, val summary: String) : TransferResultUiState
    data class Cancelled(val summary: String) : TransferResultUiState
}

data class TransferUiState(
    val draft: TransferTopologyDraft = TransferTopologyDraft(),
    val preview: TransferPreviewSummary? = null,
    val result: TransferResultUiState = TransferResultUiState.NotStarted,
    val message: String? = null,
) {
    val validationIssues: List<TransferValidationIssue> = draft.validationIssues()
    val canPreview: Boolean = validationIssues.isEmpty()
    val canRun: Boolean = canRunTransfer(draft, preview)
}

fun canRunTransfer(draft: TransferTopologyDraft, preview: TransferPreviewSummary?): Boolean {
    if (draft.validationIssues().isNotEmpty()) return false
    if (preview == null) return false
    if (preview.draftFingerprint != draft.fingerprint()) return false
    if (preview.planToken.isBlank()) return false
    return preview.isExecutable
}

fun BridgeResultEnvelope.toTransferPreviewSummary(draft: TransferTopologyDraft): TransferPreviewSummary {
    val plan = artifacts.firstOrNull { it.label == "transfer_plan" }
    val token = plan?.sha256?.ifBlank { null } ?: plan?.metadata?.get("plan_token").orEmpty()
    val topology = plan?.metadata?.get("topology_label") ?: buildString {
        append(draft.mode.displayName)
        append(" · ")
        append(draft.sources.size)
        append(if (draft.sources.size == 1) " source" else " sources")
        append(" → ")
        append(draft.destination?.label ?: "destination")
    }
    val mappings = artifacts.asSequence()
        .filter { it.label == "transfer_mapping" || it.label == "transfer_directory_mapping" }
        .mapNotNull { artifact ->
            val relativePath = artifact.metadata["relative_path"] ?: artifact.path.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TransferMappingSummary(
                sourceLabel = artifact.metadata["source_label"] ?: artifact.metadata["source"]?.substringAfterLast('/') ?: "source",
                destinationLabel = artifact.metadata["destination_label"] ?: artifact.metadata["destination"]?.substringAfterLast('/') ?: artifact.path.substringAfterLast('/'),
                relativePath = relativePath,
                action = when (artifact.metadata["action"]?.lowercase()) {
                    "update" -> TransferMappingAction.Update
                    "skip" -> TransferMappingAction.Skip
                    "delete" -> TransferMappingAction.Delete
                    else -> TransferMappingAction.Create
                },
            )
        }.take(250).toList()
    val blockingErrors = errors.filter { it.code.contains("collision", true) || it.code.contains("overlap", true) }
    return TransferPreviewSummary(
        requestId = requestId,
        planToken = token,
        draftFingerprint = draft.fingerprint(),
        topologyLabel = topology,
        mappings = mappings,
        collisionSummary = TransferCollisionSummary(
            collisions = blockingErrors.filter { it.code.contains("collision", true) }.map { it.message },
            overlaps = blockingErrors.filter { it.code.contains("overlap", true) }.map { it.message },
            symlinkPolicy = draft.symlinkPolicy,
            specialFilePolicy = draft.specialFilePolicy,
        ),
        verificationPlan = TransferVerificationPlan(enabled = draft.verifyAfterTransfer, checksum = draft.checksum),
        warnings = errors.filterNot { it in blockingErrors }.map { it.message } +
            if (artifacts.any { it.label == "transfer_mapping_truncated" }) listOf("Transfer review contains more mappings than shown.") else emptyList(),
    )
}

fun BridgeResultEnvelope.toTransferResultUiState(): TransferResultUiState = when (status) {
    BridgeResultStatus.Success -> TransferResultUiState.Succeeded(summary.ifBlank { "Transfer completed." })
    BridgeResultStatus.Cancelled -> TransferResultUiState.Cancelled(summary.ifBlank { "Transfer was cancelled." })
    BridgeResultStatus.Failure -> when {
        errors.any { it.code.contains("partial", ignoreCase = true) } -> TransferResultUiState.PartialFailure(
            errors = errors,
            summary = summary.ifBlank { "Transfer completed with partial failures." },
        )
        errors.any { it.code.contains("verify", ignoreCase = true) || it.code.contains("verification", ignoreCase = true) || it.code.contains("checksum", ignoreCase = true) } -> TransferResultUiState.VerificationFailed(
            errors = errors,
            summary = summary.ifBlank { "Transfer verification failed." },
        )
        else -> TransferResultUiState.Failed(errors = errors, summary = summary.ifBlank { "Transfer failed." })
    }
}

private fun String.stableToken(): String {
    var hash = 1125899906842597L
    for (char in this) {
        hash = 31 * hash + char.code
    }
    val unsigned = hash.toULong().toString(16).padStart(16, '0')
    return unsigned.repeat(4).take(64)
}
