package com.mikeyphw.bkx.android.app.runtime

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.mikeyphw.bkx.android.app.service.BkxOperationForegroundService
import com.mikeyphw.bkx.android.automation.BkxTaskerConditionPublisher
import com.mikeyphw.bkx.android.core.backend.BackendPort
import com.mikeyphw.bkx.android.core.bridge.BridgeArtifact
import com.mikeyphw.bkx.android.core.bridge.BridgeError
import com.mikeyphw.bkx.android.core.bridge.BridgeProgressEnvelope
import com.mikeyphw.bkx.android.core.files.ProviderDestinationPort
import com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection
import com.mikeyphw.bkx.android.core.files.ProviderPublicationCancelled
import com.mikeyphw.bkx.android.core.files.ProviderPublicationException
import com.mikeyphw.bkx.android.core.bridge.BridgeFileLayout
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.operations.ActiveOperation
import com.mikeyphw.bkx.android.core.operations.ActiveOperationStatus
import com.mikeyphw.bkx.android.core.operations.OperationClassifier
import com.mikeyphw.bkx.android.core.operations.OperationFailureMapper
import com.mikeyphw.bkx.android.core.operations.OperationFailureUiState
import com.mikeyphw.bkx.android.core.operations.OperationProgressTracker
import com.mikeyphw.bkx.android.core.operations.OperationResultUiState
import com.mikeyphw.bkx.android.core.operations.OperationRuntimeState
import com.mikeyphw.bkx.android.core.operations.OperationStateStore
import com.mikeyphw.bkx.android.core.operations.bounded
import com.mikeyphw.bkx.android.core.operations.toOperationResultUiState
import com.mikeyphw.bkx.android.core.runs.RunArtifactSummary
import com.mikeyphw.bkx.android.core.runs.RunStatus
import com.mikeyphw.bkx.android.core.runs.RunSummary
import com.mikeyphw.bkx.android.core.runs.RunSummaryStore
import com.mikeyphw.bkx.android.core.runs.VerificationState
import com.mikeyphw.bkx.android.core.settings.ProgressPreference
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Process-scoped owner for embedded BKX execution.
 *
 * Long operations outlive individual Activities/ViewModels. Runtime state is
 * persisted and also published as a StateFlow so a recreated UI immediately
 * reconnects to truthful progress. The foreground service is refreshed from
 * the same authoritative state rather than maintaining a second progress view.
 */
class BkxOperationCoordinator(
    context: Context?,
    private val backendPort: BackendPort,
    private val runSummaryStore: RunSummaryStore,
    private val operationStateStore: OperationStateStore,
    private val requestBaseDirectoryPath: String,
    private val progressPreferenceProvider: () -> ProgressPreference = { ProgressPreference.EventDriven },
    private val taskerConditionPublisher: BkxTaskerConditionPublisher? = null,
    private val providerDestinationPort: ProviderDestinationPort? = null,
) {
    private val appContext = context?.let { it.applicationContext ?: it }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()
    private val progressTracker = OperationProgressTracker()
    private val executions = ConcurrentHashMap<String, ExecutionSlot>()
    private val _runtimeState = MutableStateFlow(OperationRuntimeState())
    val runtimeState: StateFlow<OperationRuntimeState> = _runtimeState.asStateFlow()


    suspend fun snapshot(): OperationRuntimeState = stateMutex.withLock {
        operationStateStore.read().bounded().also { _runtimeState.value = it }
    }

    suspend fun execute(
        request: BridgeRequestEnvelope,
        recordInHistory: Boolean,
        manageForeground: Boolean = true,
        publication: ProviderDestinationSelection? = null,
        listingSuperseded: () -> Boolean = { false },
    ): OperationOutcome {
        val stageOnly = request.payload["saf_stage_only"]?.jsonPrimitive?.booleanOrNull == true
        if ((publication != null) != (stageOnly && request.operation == "backup.create") ||
            (publication != null && (providerDestinationPort == null ||
                (request.payload["destination"] as? JsonObject)?.get("staged_directory_path")?.jsonPrimitive?.contentOrNull != publication.stagingDirectory ||
                (request.payload["destination"] as? JsonObject)?.get("destination_id")?.jsonPrimitive?.contentOrNull != publication.leaseId))) {
            return OperationOutcome.Failed(OperationFailureMapper.fromProtocolException("Provider output requires the exact selected destination and stage-only backup request."))
        }
        val candidate = CompletableDeferred<OperationOutcome>()
        val fingerprint = requestFingerprint(request) + (publication?.uri?.let { "|provider:${it.length}:$it" } ?: "")
        val slot = ExecutionSlot(fingerprint, candidate, publication,
            listingCancellation = if (request.operation == "filesystem.list" && !recordInHistory) FilesystemListingCancellation(listingSuperseded) else null)
        val existing = executions.putIfAbsent(request.requestId, slot)
        if (existing != null) {
            return if (existing.requestFingerprint == fingerprint) {
                existing.outcome.await()
            } else {
                OperationOutcome.Failed(duplicateRequestFailure(request.requestId))
            }
        }

        scope.launch {
            val outcome = try {
                executeOwned(request, recordInHistory, manageForeground, fingerprint, slot)
            } catch (error: Throwable) {
                val failure = OperationFailureMapper.fromProtocolException(
                    "BKX runtime failed before execution could establish a final result: ${error.message ?: error::class.java.simpleName}",
                )
                val failedState = try {
                    mutateState { state ->
                        val active = state.activeFor(request.requestId)
                        if (active == null) state else progressTracker.fail(
                            state,
                            request.requestId,
                            failure,
                            System.currentTimeMillis(),
                        )
                    }
                } catch (_: Throwable) {
                    // Persistence failure must never leave the caller suspended.
                    null
                }
                taskerConditionPublisher?.operationFailed(request, failedState?.activeFor(request.requestId), failure)
                OperationOutcome.Failed(failure)
            } finally {
                executions.remove(request.requestId, slot)
            }
            candidate.complete(outcome)
        }
        return candidate.await()
    }

    /** Cancel only a superseded read-only listing, never its shared engine session. */
    fun cancelFilesystemListing(requestId: String) {
        val slot = executions[requestId] ?: return
        if (slot.listingCancellation?.supersede() != true) return
        scope.launch {
            try {
                val files = BridgeFileLayout.forRequest(requestBaseDirectoryPath, requestId)
                val submission = backendPort.cancelListing(requestId, files.cancelFilePath)
                if (!submission.accepted) android.util.Log.w("BKX", "Directory cancellation not acknowledged")
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (_: Exception) { android.util.Log.w("BKX", "Directory cancellation could not be sent") }
        }
    }

    suspend fun cancel(
        requestId: String,
        cancelRequestId: String,
        manageForeground: Boolean = true,
    ): OperationOutcome {
        val files = runCatching { BridgeFileLayout.forRequest(requestBaseDirectoryPath, requestId) }
            .getOrElse { return OperationOutcome.Failed(invalidCancelTargetFailure(requestId, it)) }
        val before = snapshot()
        val activeBefore = before.activeFor(requestId)
        if (activeBefore == null || !OperationClassifier.isActive(activeBefore.status)) {
            return OperationOutcome.Failed(notCancellableFailure(requestId))
        }
        val slot = executions[requestId]
        if (slot?.publication != null) synchronized(slot) {
            if (slot.publicationCommitted) return OperationOutcome.Failed(notCancellableFailure(requestId))
            slot.cancelled.set(true)
        }
        val state = mutateState { current ->
            val active = current.activeFor(requestId) ?: return@mutateState current
            if (!OperationClassifier.isActive(active.status)) return@mutateState current
            progressTracker.markCancelling(current, requestId, cancelRequestId, System.currentTimeMillis())
        }
        if (manageForeground) state.activeFor(requestId)?.let { updateForeground(it) }

        if (slot?.publication != null) {
            // Once provider copy starts, the Go engine has already finished. Do not send a stale
            // cancellation to another engine route, and never publish after a cancellation.
            if (slot.publishing.get()) return OperationOutcome.CancellationAccepted(requestId)
        }
        val submission = backendPort.cancel(requestId, files.cancelFilePath)
        if (!submission.accepted) {
            if (slot?.publication != null) return OperationOutcome.CancellationAccepted(requestId)
            val failure = OperationFailureMapper.fromBackendReadiness(submission.readiness)
            mutateState { current -> progressTracker.fail(current, requestId, failure, System.currentTimeMillis()) }
            if (manageForeground) stopForegroundShellIfIdle(requestId)
            return OperationOutcome.Failed(failure)
        }
        return OperationOutcome.CancellationAccepted(requestId)
    }

    fun recoverInterruptedOperations() {
        scope.launch { initializeAndRecoverInterruptedOperations() }
    }

    suspend fun initializeAndRecoverInterruptedOperations(): OperationRuntimeState {
        val now = System.currentTimeMillis()
        val before = snapshot()
        val interrupted = before.activeOperations.values
            .filter { operation -> operation.status in ACTIVE_STATUSES && !executions.containsKey(operation.requestId) }
        if (interrupted.isEmpty()) return before
        val providerRecovery = runCatching { providerDestinationPort?.recoverInterruptedPublications().orEmpty() }
            .getOrElse { listOf("Provider recovery evidence is unavailable; no transaction was replayed.") }
        val recoveryDetail = providerRecovery.take(3).joinToString(" ")
        val failure = OperationFailureMapper.interrupted(
            "BKX was interrupted before a final result was committed. Partial temporary artifacts were not promoted as successful output." +
                if (recoveryDetail.isEmpty()) "" else " $recoveryDetail" + if (providerRecovery.size > 3) " Additional provider records remain pending." else "",
        )
        val recovered = mutateState { state ->
            var next = state
            interrupted.forEach { operation ->
                next = progressTracker.interrupt(
                    state = next,
                    requestId = operation.requestId,
                    failure = failure,
                    nowEpochMillis = now,
                )
            }
            next
        }
        interrupted.forEach { operation -> taskerConditionPublisher?.operationInterrupted(operation, failure) }
        return recovered
    }

    private suspend fun executeOwned(
        request: BridgeRequestEnvelope,
        recordInHistory: Boolean,
        manageForeground: Boolean,
        requestFingerprint: String,
        slot: ExecutionSlot,
    ): OperationOutcome {
        val selection = slot.publication
        val port = providerDestinationPort
        if (selection != null && (port == null || !port.claim(selection))) {
            return OperationOutcome.Failed(OperationFailureMapper.fromProtocolException("Provider grant or output lease was lost or already consumed. Select the destination again."))
        }
        try {
            return executeOwnedConcurrent(request, recordInHistory, manageForeground, requestFingerprint, slot)
        } finally {
            if (selection != null && !slot.outputReleased.get()) port?.release(selection)
        }
    }

    private suspend fun executeOwnedConcurrent(
        request: BridgeRequestEnvelope,
        recordInHistory: Boolean,
        manageForeground: Boolean,
        requestFingerprint: String,
        slot: ExecutionSlot,
    ): OperationOutcome {
        val files = BridgeFileLayout.forRequest(requestBaseDirectoryPath, request.requestId)
        val startedAt = System.currentTimeMillis()
        val startedState = mutateState { state ->
            progressTracker.trackStarted(
                state = state,
                requestId = request.requestId,
                operation = request.operation,
                effectiveOperation = OperationClassifier.effectiveOperation(request.operation, request.payload),
                startedAtEpochMillis = startedAt,
                cancelFilePath = files.cancelFilePath,
                requestFingerprint = requestFingerprint,
            )
        }
        startedState.activeFor(request.requestId)?.let { operation ->
            taskerConditionPublisher?.operationStarted(request, operation)
            if (manageForeground && OperationClassifier.requiresForeground(operation) && !updateForeground(operation)) {
                val failure = foregroundStartFailure(operation)
                val failedState = mutateState { state -> progressTracker.fail(state, request.requestId, failure, System.currentTimeMillis()) }
                taskerConditionPublisher?.operationFailed(request, failedState.activeFor(request.requestId), failure)
                return OperationOutcome.Failed(failure)
            }
        }
        val progressPoller = startProgressPoller(request, manageForeground)
        var terminalNotification: Pair<ActiveOperation, OperationResultUiState>? = null

        return try {
            val listing = slot.listingCancellation
            val submission = if (listing == null) backendPort.submit(request, files)
                else if (!listing.beginDispatch()) null
                else backendPort.submitCancellableListing(request, files, listing::isSuperseded)
            slot.listingCancellation?.finish()
            if (submission != null && !submission.accepted) {
                val failure = OperationFailureMapper.fromBackendReadiness(submission.readiness)
                val failedState = mutateState { state -> progressTracker.fail(state, request.requestId, failure, System.currentTimeMillis()) }
                failedState.activeFor(request.requestId)?.let { operation ->
                    terminalNotification = operation to OperationResultUiState.Failed(failure)
                    taskerConditionPublisher?.operationFailed(request, operation, failure)
                } ?: taskerConditionPublisher?.operationFailed(request, null, failure)
                OperationOutcome.Failed(failure)
            } else {
                val engineResult = if (submission == null || slot.listingCancellation?.isSuperseded() == true) {
                    BridgeResultEnvelope(request.protocolVersion, request.requestId, BridgeResultStatus.Cancelled, "Directory listing superseded before dispatch.")
                } else {
                    backendPort.readFinalResult(File(files.resultFilePath).readText())
                }
                check(engineResult.requestId == request.requestId) { "BKX result request id mismatch." }
                val result = if (slot.publication != null) {
                    slot.publishing.set(true)
                    progressPoller.cancelAndJoin()
                    val publishingState = mutateState { current ->
                        val active = current.activeFor(request.requestId) ?: return@mutateState current
                        progressTracker.consume(current, BridgeProgressEnvelope(
                            request.protocolVersion, request.requestId, seq = active.lastSeq + 1,
                            phase = "provider_publication", message = "Publishing and reopening the provider archive…", progress = 0.0,
                        ), System.currentTimeMillis())
                    }
                    publishingState.activeFor(request.requestId)?.let { if (manageForeground) updateForeground(it) }
                    finishProviderPublication(slot, engineResult)
                } else engineResult
                val completedAt = System.currentTimeMillis()
                val completedState = mutateState { state -> progressTracker.finish(state, result, completedAt) }
                completedState.activeFor(request.requestId)?.let { operation ->
                    terminalNotification = operation to result.toOperationResultUiState()
                    taskerConditionPublisher?.operationTerminal(request, operation, result)
                }
                if (recordInHistory) persistRun(request, startedAt, completedAt, result)
                OperationOutcome.Completed(result)
            }
        } catch (error: Throwable) {
            val failure = OperationFailureMapper.fromProtocolException(
                "BKX execution ended without a trustworthy final result: ${error.message ?: error::class.java.simpleName}",
            )
            val failedState = mutateState { state -> progressTracker.fail(state, request.requestId, failure, System.currentTimeMillis()) }
            failedState.activeFor(request.requestId)?.let { operation ->
                terminalNotification = operation to OperationResultUiState.Failed(failure)
                taskerConditionPublisher?.operationFailed(request, operation, failure)
            } ?: taskerConditionPublisher?.operationFailed(request, null, failure)
            OperationOutcome.Failed(failure)
        } finally {
            progressPoller.cancel()
            slot.listingCancellation?.finish()
            if (manageForeground && OperationClassifier.requiresForeground(OperationClassifier.effectiveOperation(request.operation, request.payload))) {
                val context = appContext
                terminalNotification?.let { (operation, result) ->
                    if (context != null) runCatching { BkxOperationForegroundService.publishTerminal(context, operation, result) }
                }
                stopForegroundShellIfIdle(request.requestId)
            }
        }
    }

    private suspend fun finishProviderPublication(slot: ExecutionSlot, engine: BridgeResultEnvelope): BridgeResultEnvelope {
        val port = requireNotNull(providerDestinationPort)
        val selection = requireNotNull(slot.publication)
        val result = if (engine.status != BridgeResultStatus.Success) engine.copy(artifacts = emptyList()) else try {
            val artifact = engine.artifacts.single()
            check(artifact.label == "backup_archive" && artifact.metadata["saf_stage_only"] == "true") { "Engine did not return an explicitly staged archive." }
            fun checkpoint() { if (slot.cancelled.get()) throw ProviderPublicationCancelled() }
            checkpoint()
            val published = port.publish(selection, artifact.path, requireNotNull(artifact.sha256), ::checkpoint) {
                synchronized(slot) {
                    checkpoint()
                    slot.publicationCommitted = true
                }
            }
            engine.copy(
                summary = "Provider backup published and reopened successfully: ${published.folderName}.",
                artifacts = published.parts.map { part -> BridgeArtifact(
                    label = "backup_archive", path = part.uri, sha256 = part.sha256, sizeBytes = part.size,
                    metadata = mapOf("display_name" to part.name, "provider_folder" to published.folderName, "logical_sha256" to published.logicalSha256, "access_route" to "SAF"),
                ) },
            )
        } catch (_: ProviderPublicationCancelled) {
            engine.copy(status = BridgeResultStatus.Cancelled, summary = "Provider publication cancelled; no completed backup retained.", artifacts = emptyList())
        } catch (error: Exception) {
            val message = error.message ?: "Provider publication failed."
            engine.copy(status = BridgeResultStatus.Failure, summary = message, artifacts = emptyList(), errors = listOf(BridgeError(
                if (error is ProviderPublicationException && !error.cleanupComplete) "saf_cleanup_unproven" else "saf_verify_publication_failed",
                message, "Review the selected provider folder and reselect it before another backup.",
            )))
        }
        val released = port.release(selection)
        slot.outputReleased.set(released)
        return if (released) result else result.copy(
            summary = result.summary + " Private output staging was retained for recovery or cleanup review.",
            errors = result.errors + BridgeError("saf_staging_cleanup_failed", "Private output staging was retained for recovery or cleanup review.", "Inspect the provider recovery warning and BKX temporary storage before another backup."),
        )
    }

    private fun startProgressPoller(request: BridgeRequestEnvelope, manageForeground: Boolean): Job = scope.launch {
        val requestId = request.requestId
        while (isActive && executions.containsKey(requestId)) {
            val progress = runCatching { backendPort.progress(requestId) }.getOrNull()
            if (progress != null) {
                val state = mutateState { current ->
                    val active = current.activeFor(requestId) ?: return@mutateState current
                    if (progress.seq <= active.lastSeq) return@mutateState current
                    progressTracker.consume(current, progress, System.currentTimeMillis())
                }
                state.activeFor(requestId)?.let { operation ->
                    taskerConditionPublisher?.operationProgress(request, operation)
                    if (manageForeground) updateForeground(operation)
                }
            }
            delay(progressPollIntervalMillis())
        }
    }

    private fun progressPollIntervalMillis(): Long = when (progressPreferenceProvider()) {
        ProgressPreference.EventDriven -> 250L
        ProgressPreference.Polling -> 1_000L
        ProgressPreference.Compact -> 2_000L
    }

    private suspend fun mutateState(transform: (OperationRuntimeState) -> OperationRuntimeState): OperationRuntimeState =
        stateMutex.withLock {
            val current = operationStateStore.read()
            val next = transform(current).bounded()
            operationStateStore.update(next)
            _runtimeState.value = next
            next
        }

    private suspend fun persistRun(request: BridgeRequestEnvelope, startedAt: Long, completedAt: Long, result: BridgeResultEnvelope) {
        val status = when (result.status) {
            BridgeResultStatus.Success -> RunStatus.Success
            BridgeResultStatus.Failure -> RunStatus.Failure
            BridgeResultStatus.Cancelled -> RunStatus.Cancelled
        }
        val uiResult = result.toOperationResultUiState()
        val verification = when {
            uiResult is OperationResultUiState.Failed && result.errors.any { it.code.contains("verify", true) } -> VerificationState.Failed
            result.artifacts.any { it.sha256 != null } -> VerificationState.Passed
            else -> VerificationState.NotRequested
        }
        runSummaryStore.upsert(
            RunSummary(
                requestId = result.requestId,
                operation = request.operation,
                jobId = request.payload["job_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                status = status,
                startedAtEpochMillis = startedAt,
                finishedAtEpochMillis = completedAt,
                durationMillis = (completedAt - startedAt).coerceAtLeast(0L),
                artifacts = result.artifacts.map { artifact ->
                    RunArtifactSummary(
                        label = artifact.label,
                        displayName = artifact.metadata["display_name"] ?: artifact.path.substringAfterLast('/').substringAfterLast('\\').ifBlank { artifact.label },
                        sha256 = artifact.sha256,
                    )
                },
                verification = verification,
                summary = result.summary.redactedSummary(),
            ),
        )
    }

    private fun updateForeground(operation: ActiveOperation): Boolean {
        if (!OperationClassifier.requiresForeground(operation) || !OperationClassifier.isActive(operation.status)) return true
        val context = appContext ?: return true
        return runCatching {
            ContextCompat.startForegroundService(
                context,
                BkxOperationForegroundService.intentFor(context, operation),
            )
            true
        }.getOrDefault(false)
    }

    private suspend fun stopForegroundShellIfIdle(completedRequestId: String) {
        val state = snapshot()
        val anotherForegroundOperationIsActive = state.activeOperations.values.any { operation ->
            operation.requestId != completedRequestId &&
                OperationClassifier.requiresForeground(operation) &&
                OperationClassifier.isActive(operation.status)
        }
        if (anotherForegroundOperationIsActive) return
        val context = appContext ?: return
        runCatching { context.stopService(Intent(context, BkxOperationForegroundService::class.java)) }
    }

    private fun String.redactedSummary(): String = lineSequence()
        .firstOrNull()
        .orEmpty()
        .replace(Regex("/data/(?:data|user/\\d+)/[^ ]+"), "private path")
        .replace(Regex("/storage/[^ ]+"), "storage path")
        .take(MAX_SUMMARY_CHARS)


    private fun requestFingerprint(request: BridgeRequestEnvelope): String = BridgeJson.json.encodeToString(request)

    private fun duplicateRequestFailure(requestId: String): OperationFailureUiState = OperationFailureUiState(
        kind = com.mikeyphw.bkx.android.core.operations.OperationFailureKind.MalformedResult,
        code = "BKX_DUPLICATE_REQUEST_MISMATCH",
        title = "Request already running",
        message = "Request ID $requestId is already bound to a different operation payload. Start a new request instead of reusing an active ID.",
        actions = listOf("Start a new request", "Open activity"),
        retryAllowed = false,
    )

    private fun invalidCancelTargetFailure(requestId: String, error: Throwable): OperationFailureUiState = OperationFailureUiState(
        kind = com.mikeyphw.bkx.android.core.operations.OperationFailureKind.MalformedResult,
        code = "BKX_INVALID_CANCEL_TARGET",
        title = "Invalid cancel target",
        message = "BKX cannot cancel request ID $requestId: ${error.message ?: error::class.java.simpleName}",
        actions = listOf("Open activity", "Start a new request"),
        retryAllowed = false,
    )

    private fun notCancellableFailure(requestId: String): OperationFailureUiState = OperationFailureUiState(
        kind = com.mikeyphw.bkx.android.core.operations.OperationFailureKind.Unknown,
        code = "BKX_REQUEST_NOT_CANCELLABLE",
        title = "Operation is not active",
        message = "No active BKX operation is available to cancel for request ID $requestId.",
        actions = listOf("Refresh activity", "Open engine diagnostics"),
        retryAllowed = true,
    )

    private fun foregroundStartFailure(operation: ActiveOperation): OperationFailureUiState = OperationFailureUiState(
        kind = com.mikeyphw.bkx.android.core.operations.OperationFailureKind.QuotaExceeded,
        code = "BKX_FOREGROUND_START_FAILED",
        title = "Could not start protected work",
        message = "Android blocked the foreground service required for ${operation.effectiveOperation}. The operation was not submitted to BKX.",
        actions = listOf("Open BKX and retry", "Check notification permission", "Open engine diagnostics"),
        retryAllowed = true,
    )

    private data class ExecutionSlot(
        val requestFingerprint: String,
        val outcome: CompletableDeferred<OperationOutcome>,
        val publication: ProviderDestinationSelection? = null,
        val listingCancellation: FilesystemListingCancellation? = null,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val publishing: AtomicBoolean = AtomicBoolean(false),
        val outputReleased: AtomicBoolean = AtomicBoolean(false),
        var publicationCommitted: Boolean = false,
    )

    sealed interface OperationOutcome {
        data class Completed(val result: BridgeResultEnvelope) : OperationOutcome
        data class Failed(val failure: OperationFailureUiState) : OperationOutcome
        data class CancellationAccepted(val requestId: String) : OperationOutcome
    }

    private companion object {
        val ACTIVE_STATUSES = setOf(ActiveOperationStatus.Queued, ActiveOperationStatus.Running, ActiveOperationStatus.Cancelling)
        const val MAX_SUMMARY_CHARS = 500
    }
}
