package com.mikeyphw.bkx.android.app

import com.mikeyphw.bkx.android.app.navigation.BkxDestination
import com.mikeyphw.bkx.android.core.archives.ArchiveBrowsePage
import com.mikeyphw.bkx.android.core.archives.ArchiveBrowsePageRequest
import com.mikeyphw.bkx.android.core.archives.ArchiveEntrySummary
import com.mikeyphw.bkx.android.core.archives.ArchiveEntryType
import com.mikeyphw.bkx.android.core.archives.ArchiveInfoSummary
import com.mikeyphw.bkx.android.core.archives.ArchiveListItem
import com.mikeyphw.bkx.android.core.archives.ArchiveLocation
import com.mikeyphw.bkx.android.core.archives.ArchiveVerificationUiState
import com.mikeyphw.bkx.android.core.archives.ArchiveWorkflowUiState
import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupPlanPreview
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.backend.BackendPort
import com.mikeyphw.bkx.android.core.backend.BackendSubmission
import com.mikeyphw.bkx.android.core.bridge.BridgeArtifact
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestFiles
import com.mikeyphw.bkx.android.core.files.DirectoryProjectionCriteria
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import java.io.File
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.backend.FakeBackendPort
import com.mikeyphw.bkx.android.core.operations.InMemoryOperationStateStore
import com.mikeyphw.bkx.android.core.operations.ActiveOperationStatus
import com.mikeyphw.bkx.android.core.operations.OperationFailureKind
import com.mikeyphw.bkx.android.core.operations.OperationFailureMapper
import com.mikeyphw.bkx.android.core.operations.OperationResultUiState
import com.mikeyphw.bkx.android.core.jobs.SavedJobDraft
import com.mikeyphw.bkx.android.core.jobs.OperationSpecV2
import com.mikeyphw.bkx.android.core.runs.InMemoryRunSummaryStore
import com.mikeyphw.bkx.android.core.bridge.BridgeError
import com.mikeyphw.bkx.android.core.bridge.BridgeProgressEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.runs.RunSummary
import com.mikeyphw.bkx.android.core.runs.RunStatus
import com.mikeyphw.bkx.android.core.restore.RestoreDraft
import com.mikeyphw.bkx.android.core.restore.RestoreExtractionConfirmation
import com.mikeyphw.bkx.android.core.restore.RestorePreviewSummary
import com.mikeyphw.bkx.android.core.restore.RestoreDestinationSelection
import com.mikeyphw.bkx.android.core.transfer.TransferEndpoint
import com.mikeyphw.bkx.android.core.transfer.TransferMappingAction
import com.mikeyphw.bkx.android.core.transfer.TransferMappingSummary
import com.mikeyphw.bkx.android.core.transfer.TransferMode
import com.mikeyphw.bkx.android.core.transfer.TransferPreviewSummary
import com.mikeyphw.bkx.android.core.transfer.TransferResultUiState
import com.mikeyphw.bkx.android.core.transfer.TransferTopologyDraft
import com.mikeyphw.bkx.android.core.transfer.TransferCollisionSummary
import com.mikeyphw.bkx.android.core.transfer.TransferVerificationPlan
import com.mikeyphw.bkx.android.core.runs.VerificationState
import com.mikeyphw.bkx.android.core.settings.AppearancePreference
import com.mikeyphw.bkx.android.core.settings.BkxSettings
import com.mikeyphw.bkx.android.core.settings.InMemorySettingsStore
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.waitUntil(timeoutMillis: Long, condition: () -> Boolean) {
    val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000
    while (!condition()) {
        advanceUntilIdle()
        if (condition()) {
            return
        }
        if (System.nanoTime() >= deadlineNanos) {
            throw AssertionError("Timed out waiting for condition")
        }
        Thread.sleep(10)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BkxAppViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun installMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun refreshBackendUpdatesStructuredReadinessState() = runTest(dispatcher) {
        val viewModel = viewModel(backend = FakeBackendPort(BackendReadiness.RootPermissionRequired))

        advanceUntilIdle()

        assertEquals(BackendReadiness.RootPermissionRequired, viewModel.state.value.readiness)
        assertEquals(false, viewModel.state.value.isRefreshing)
    }

    @Test
    fun loadsRecentRunsAndSwitchesDestinationsThroughTypedEvents() = runTest(dispatcher) {
        val runs = InMemoryRunSummaryStore(
            listOf(
                RunSummary(
                    requestId = "req-1",
                    operation = "backup.plan",
                    status = RunStatus.Success,
                    startedAtEpochMillis = 100,
                    durationMillis = 25,
                    verification = VerificationState.Passed,
                    summary = "planned safely",
                ),
            ),
        )
        val viewModel = viewModel(runSummaryStore = runs)

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.SelectDestination(BkxDestination.More))

        assertEquals(BkxDestination.More, viewModel.state.value.selectedDestination)
        assertEquals("req-1", viewModel.state.value.recentRuns.single().requestId)
    }


    @Test
    fun backupAndArchiveEventsUpdateTypedScreenState() = runTest(dispatcher) {
        val viewModel = viewModel()
        val draft = BackupPlanDraft(
            source = BackupSourceSelection("src", "Source", "/shared/bkx/source"),
            destination = BackupDestinationSelection("dst", "Destination", "/shared/bkx/destination"),
        )
        val preview = BackupPlanPreview(
            requestId = "req-plan",
            planToken = "token",
            draftFingerprint = draft.fingerprint(),
        )
        val archive = ArchiveLocation("archive", "backup.bkx", "/shared/bkx/backup.bkx")
        val browsePage = ArchiveBrowsePage(
            request = ArchiveBrowsePageRequest(archive = archive, pageSize = 1),
            entries = listOf(ArchiveEntrySummary("manifest.json", ArchiveEntryType.File)),
            nextPageToken = "next",
        )

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.UpdateBackupDraft(draft))
        viewModel.onEvent(BkxHomeEvent.ApplyBackupPlanPreview(preview))
        viewModel.onEvent(BkxHomeEvent.SelectArchive(archive))
        viewModel.onEvent(BkxHomeEvent.ApplyArchiveList(listOf(ArchiveListItem(archive = archive, sizeBytes = 128))))
        viewModel.onEvent(BkxHomeEvent.ApplyArchiveInfo(ArchiveInfoSummary(archive = archive, entryCount = 1)))
        viewModel.onEvent(BkxHomeEvent.ApplyArchiveBrowsePage(browsePage))
        viewModel.onEvent(
            BkxHomeEvent.ApplyArchiveVerification(
                BridgeResultEnvelope(
                    protocolVersion = 1,
                    requestId = "req-verify",
                    status = BridgeResultStatus.Failure,
                    summary = "corrupt",
                    errors = listOf(BridgeError("archive_corrupt", "hash mismatch")),
                ),
            ),
        )

        assertEquals(true, viewModel.state.value.backupPlanning.canCreateBackup)
        assertEquals("backup.bkx", viewModel.state.value.archiveReadOnly.selectedArchive?.displayName)
        assertTrue(viewModel.state.value.archiveReadOnly.listState is ArchiveWorkflowUiState.Content)
        assertTrue(viewModel.state.value.archiveReadOnly.infoState is ArchiveWorkflowUiState.Content)
        assertEquals(true, viewModel.state.value.archiveReadOnly.hasMoreBrowsePages)
        assertTrue(viewModel.state.value.archiveReadOnly.verification is ArchiveVerificationUiState.Failed)
    }

    @Test
    fun realReviewDispatchAcceptsBoundPreviewAndSuppressesDuplicateTap() = runTest(dispatcher) {
        val backend = FakeBackendPort(finalResult = BridgeResultEnvelope(
            protocolVersion = 1, requestId = "placeholder", status = BridgeResultStatus.Success,
            summary = "review complete",
        ))
        val viewModel = viewModel(backend = backend)
        val draft = BackupPlanDraft(
            source = BackupSourceSelection("src", "Source", "/shared/bkx/source"),
            destination = BackupDestinationSelection("dst", "Destination", "/shared/bkx/destination"),
        )
        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.SelectDestination(BkxDestination.Backup))
        viewModel.onEvent(BkxHomeEvent.UpdateBackupDraft(draft))
        viewModel.onEvent(BkxHomeEvent.RequestBackupPlan)
        val id = requireNotNull(viewModel.state.value.backupPlanning.planRequestId)
        assertEquals("backup_review_in_progress", viewModel.state.value.actionGate(BkxProductAction.ReviewBackup).reasonCode)
        viewModel.onEvent(BkxHomeEvent.RequestBackupPlan)
        assertEquals(id, viewModel.state.value.backupPlanning.planRequestId)
        waitUntil(timeoutMillis = 5_000) { viewModel.state.value.backupPlanning.preview != null }
        waitUntil(timeoutMillis = 5_000) { viewModel.state.value.actionGate(BkxProductAction.StartBackup).allowed }
        assertEquals(id, viewModel.state.value.backupPlanning.preview?.requestId)
        assertEquals(draft.fingerprint(), viewModel.state.value.backupPlanning.preview?.draftFingerprint)
        assertTrue(viewModel.state.value.backupPlanning.canCreateBackup)
        assertEquals(1, backend.submittedRequests.count { it.first.operation == "backup.plan" })
    }

    @Test
    fun unsuccessfulReviewClearsPendingRequestAndCanBeRetried() = runTest(dispatcher) {
        val backend = FakeBackendPort(finalResult = BridgeResultEnvelope(
            protocolVersion = 1, requestId = "placeholder", status = BridgeResultStatus.Failure,
            summary = "review failed", errors = listOf(BridgeError("validation_error", "review failed")),
        ))
        val viewModel = viewModel(backend = backend)
        val draft = BackupPlanDraft(
            source = BackupSourceSelection("src", "Source", "/shared/bkx/source"),
            destination = BackupDestinationSelection("dst", "Destination", "/shared/bkx/destination"),
        )
        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.SelectDestination(BkxDestination.Backup))
        viewModel.onEvent(BkxHomeEvent.UpdateBackupDraft(draft))
        viewModel.onEvent(BkxHomeEvent.RequestBackupPlan)
        val firstId = requireNotNull(viewModel.state.value.backupPlanning.planRequestId)
        waitUntil(timeoutMillis = 5_000) { viewModel.state.value.backupPlanning.planRequestId == null &&
            viewModel.state.value.actionGate(BkxProductAction.ReviewBackup).allowed }
        assertEquals(null, viewModel.state.value.backupPlanning.preview)
        assertTrue(!viewModel.state.value.backupPlanning.canCreateBackup)
        viewModel.onEvent(BkxHomeEvent.RequestBackupPlan)
        val secondId = requireNotNull(viewModel.state.value.backupPlanning.planRequestId)
        assertTrue(firstId != secondId)
        waitUntil(timeoutMillis = 5_000) { viewModel.state.value.backupPlanning.planRequestId == null }
        assertEquals(2, backend.submittedRequests.count { it.first.operation == "backup.plan" })
    }

    @Test
    fun restoreAndTransferEventsUpdateTypedSafetyState() = runTest(dispatcher) {
        val viewModel = viewModel()
        val archive = ArchiveLocation("archive", "backup.bkx", "/shared/bkx/backup.bkx")
        val restoreDraft = RestoreDraft(
            archive = archive,
            destination = RestoreDestinationSelection("restore-dst", "Restore output", "/shared/bkx/restores"),
        )
        val restorePreview = RestorePreviewSummary(
            requestId = "restore-preview",
            draftFingerprint = restoreDraft.fingerprint(),
            planToken = "restore-plan",
            selectedPathCount = 0,
            fullRestore = true,
        )
        val transferDraft = TransferTopologyDraft(
            mode = TransferMode.Push,
            sources = listOf(TransferEndpoint("src", "Source", "/shared/bkx/backup.bkx")),
            destination = TransferEndpoint("dst", "Remote", "rclone://drive/backups", isRemote = true),
        )
        val transferPreview = TransferPreviewSummary(
            requestId = "transfer-preview",
            planToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            draftFingerprint = transferDraft.fingerprint(),
            topologyLabel = "push archive",
            mappings = listOf(TransferMappingSummary("Source", "Remote", "backup.bkx", TransferMappingAction.Create)),
            collisionSummary = TransferCollisionSummary(),
            verificationPlan = TransferVerificationPlan(enabled = true),
        )

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.UpdateRestoreDraft(restoreDraft))
        viewModel.onEvent(BkxHomeEvent.ApplyRestorePreview(restorePreview))
        viewModel.onEvent(
            BkxHomeEvent.ConfirmRestoreExtraction(
                RestoreExtractionConfirmation(
                    draftFingerprint = restoreDraft.fingerprint(),
                    planToken = "restore-plan",
                    acknowledgedOverwriteCount = 0,
                    confirmationPhrase = RestoreExtractionConfirmation.CONFIRMATION_PHRASE,
                    confirmedAtEpochMillis = 1_786_000_000_000,
                ),
            ),
        )
        viewModel.onEvent(BkxHomeEvent.UpdateTransferDraft(transferDraft))
        viewModel.onEvent(BkxHomeEvent.ApplyTransferPreview(transferPreview))
        viewModel.onEvent(
            BkxHomeEvent.ApplyTransferResult(
                BridgeResultEnvelope(
                    protocolVersion = 1,
                    requestId = "transfer-run",
                    status = BridgeResultStatus.Failure,
                    summary = "partial",
                    errors = listOf(BridgeError("partial_failure", "one file failed")),
                ),
            ),
        )

        assertEquals(true, viewModel.state.value.restore.canExtract)
        assertEquals(true, viewModel.state.value.transfer.canRun)
        assertTrue(viewModel.state.value.transfer.result is TransferResultUiState.PartialFailure)
    }



    @Test
    fun settingsUpdatesArePersistedAndAppliedToUiState() = runTest(dispatcher) {
        val store = InMemorySettingsStore()
        val viewModel = BkxAppViewModel(
            backendPort = FakeBackendPort(),
            runSummaryStore = InMemoryRunSummaryStore(),
            operationStateStore = InMemoryOperationStateStore(),
            settingsStore = store,
        )

        advanceUntilIdle()
        val updated = BkxSettings(appearance = AppearancePreference.Dark, dynamicColor = false)
        viewModel.onEvent(BkxHomeEvent.UpdateSettings(updated))
        advanceUntilIdle()

        assertEquals(updated, viewModel.state.value.settings)
        assertEquals(updated, store.read())
    }

    @Test
    fun notificationFocusOpensActivityInsteadOfDiagnosticsHome() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.TrackOperationStarted("focus-op", "backup.create", 100))
        viewModel.onEvent(BkxHomeEvent.FocusActiveOperation("focus-op"))

        assertEquals(BkxDestination.Activity, viewModel.state.value.selectedDestination)
        assertEquals("focus-op", viewModel.state.value.operationRuntime.focusedRequestId)
    }

    @Test
    fun operationEventsUpdateReconnectProgressCancellationAndTypedFailures() = runTest(dispatcher) {
        val viewModel = viewModel()

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.TrackOperationStarted("op-1", "backup.create", 100))
        viewModel.onEvent(
            BkxHomeEvent.ConsumeOperationProgress(
                BridgeProgressEnvelope(requestId = "op-1", seq = 1, phase = "scanning", message = "Scanning", progress = 0.25),
                observedAtEpochMillis = 125,
            ),
        )
        viewModel.onEvent(BkxHomeEvent.RequestOperationCancellation("op-1", "cancel-op-1", 130))
        viewModel.onEvent(
            BkxHomeEvent.ApplyOperationFailure(
                requestId = "op-1",
                failure = OperationFailureMapper.timeout(),
                failedAtEpochMillis = 200,
            ),
        )
        advanceUntilIdle()

        val runtime = viewModel.state.value.operationRuntime
        assertEquals("scanning", runtime.progressEvents["op-1"].orEmpty().single().phase)
        assertEquals(OperationFailureKind.BackendTimeout, runtime.failureStates["op-1"]?.kind)
        assertTrue(viewModel.state.value.operationResult is OperationResultUiState.Failed)
    }

    @Test
    fun submitOperationCancellationDispatchesBackendCancelAndKeepsCancellingState() = runTest(dispatcher) {
        val backend = FakeBackendPort()
        val requestRoot = Files.createTempDirectory("bkx-cancel-requests").toAbsolutePath().toString()
        val cancelFilePath = "$requestRoot/op-cancel/cancel.json"
        val viewModel = viewModel(backend = backend, requestBaseDirectoryPath = requestRoot)

        advanceUntilIdle()
        viewModel.onEvent(
            BkxHomeEvent.TrackOperationStarted(
                requestId = "op-cancel",
                operation = "transfer.run",
                startedAtEpochMillis = 100,
                cancelFilePath = cancelFilePath,
            ),
        )
        viewModel.onEvent(
            BkxHomeEvent.SubmitOperationCancellation(
                requestId = "op-cancel",
                cancelFilePath = cancelFilePath,
                cancelRequestId = "cancel-op-cancel",
                requestedAtEpochMillis = 150,
            ),
        )
        advanceUntilIdle()

        assertEquals("op-cancel", backend.cancellations.single().first)
        assertEquals(cancelFilePath, backend.cancellations.single().second)
        assertEquals(ActiveOperationStatus.Cancelling, viewModel.state.value.operationRuntime.activeFor("op-cancel")?.status)
    }

    @Test
    fun rejectedBackendCancellationRendersTypedFailure() = runTest(dispatcher) {
        val backend = FakeBackendPort(BackendReadiness.RootPermissionRequired)
        val viewModel = viewModel(backend = backend)

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.TrackOperationStarted("op-cancel", "backup.create", 100, "/tmp/bkx/op-cancel/cancel.json"))
        viewModel.onEvent(
            BkxHomeEvent.SubmitOperationCancellation(
                requestId = "op-cancel",
                cancelFilePath = "/tmp/bkx/op-cancel/cancel.json",
                cancelRequestId = "cancel-op-cancel",
                requestedAtEpochMillis = 150,
            ),
        )
        advanceUntilIdle()

        assertEquals(OperationFailureKind.PermissionDenied, viewModel.state.value.operationRuntime.failureStates["op-cancel"]?.kind)
        assertTrue(viewModel.state.value.operationResult is OperationResultUiState.Failed)
    }


    @Test
    fun domainFailureDoesNotMutateSavedJobAsSuccess() = runTest(dispatcher) {
        val backend = FakeBackendPort(
            readiness = BackendReadiness.Ready("0.0.1", 1, setOf("jobs.create"), "go-native-android"),
            finalResult = BridgeResultEnvelope(
                protocolVersion = 1,
                requestId = "placeholder",
                status = BridgeResultStatus.Failure,
                summary = "bad job",
                errors = listOf(BridgeError("validation_error", "bad job")),
            ),
        )
        val viewModel = viewModel(backend = backend)
        val draft = SavedJobDraft(
            jobId = "job-fail",
            name = "Failing job",
            operation = OperationSpecV2(operation = "backup.create"),
        )

        advanceUntilIdle()
        viewModel.onEvent(BkxHomeEvent.CreateSavedJob(draft))
        waitUntil(timeoutMillis = 5_000) { viewModel.state.value.savedJobs.actionInProgress == null }
        advanceUntilIdle()

        val savedJobState = viewModel.state.value.savedJobs
        assertEquals(null, savedJobState.actionInProgress)
        assertTrue(
            "Expected saved job failure message to preserve backend error detail, got: ${savedJobState.lastActionMessage}",
            savedJobState.lastActionMessage.orEmpty().contains("bad job"),
        )
    }

    // Real backend serialization and result publication with a runtime-version fixture.
    @Test fun runtimeDowngradePreservesProjectionThroughEmbeddedBackend() = runTest(dispatcher) {
        val root = "/storage/emulated/0/legacy"
        val total = 131
        val rawRequests = mutableListOf<Pair<Int, Int>>()
        var projectedRequests = 0
        val gateway = object : com.mikeyphw.bkx.android.embedded.EmbeddedRuntimeGateway {
            override suspend fun readinessJson() = """{"protocol_version":1,"backend_version":"1.0.0","runtime":"go-native-android","python_version":"none","capabilities":["filesystem.list"]}"""
            override suspend fun executeJson(requestJson: String): String {
                val request = BridgeJson.json.decodeFromString(BridgeRequestEnvelope.serializer(), requestJson)
                val result = if (request.operation != "filesystem.list") {
                    BridgeResultEnvelope(1, request.requestId, BridgeResultStatus.Success, "OK")
                } else {
                    val offset = request.payload.getValue("offset").jsonPrimitive.int
                    val limit = request.payload.getValue("limit").jsonPrimitive.int
                    val adaptive = "directory_adaptive_pages" in request.payload
                    val projected = "directory_projection" in request.payload
                    if (projected) { check(adaptive); projectedRequests++ }
                    if (!adaptive) { check(!projected && limit == 64); rawRequests.add(offset to limit) }
                    val rows = (offset until minOf(total, offset + limit)).map {
                        val ext = if (it % 2 == 0) "zip" else "txt"
                        BridgeArtifact("file", "$root/item-${it.toString().padStart(3, '0')}.$ext", sizeBytes = it.toLong())
                    }
                    val metadata = com.mikeyphw.bkx.android.core.files.StructuredDirectoryPage(
                        version = if (adaptive && !projected) 2 else 1,
                        requestedPath = root, resolvedPath = root, route = "native",
                        snapshotId = request.payload.getValue("directory_snapshot_id").jsonPrimitive.content,
                        mountIdentity = "", showHidden = request.payload.getValue("show_hidden").jsonPrimitive.content.toBooleanStrict(),
                        requestedLimit = limit, effectiveLimit = limit, offset = offset,
                        returned = rows.size, total = total, hasMore = offset + rows.size < total)
                    BridgeResultEnvelope(1, request.requestId, BridgeResultStatus.Success,
                        "Listed ${rows.size} of $total entries in $root.", artifacts = rows, directoryPage = metadata)
                }
                return BridgeJson.json.encodeToString(BridgeResultEnvelope.serializer(), result)
            }
            override suspend fun progressJson(requestId: String) = "{}"
            override suspend fun cancelJson(requestId: String) = """{"protocol_version":1,"request_id":"$requestId","status":"success","summary":"cancel recorded"}"""
        }
        val directory = Files.createTempDirectory("bkx-embedded-projection-vm").toFile()
        val backend = com.mikeyphw.bkx.android.embedded.EmbeddedBkxBackend(gateway, dispatcher)
        val vm = BkxAppViewModel(backend, InMemoryRunSummaryStore(), InMemoryOperationStateStore(), InMemorySettingsStore(),
            requestBaseDirectoryPath = directory.absolutePath)
        try {
            advanceUntilIdle()
            vm.onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, root))
            waitUntil(15000) { vm.state.value.filesystemBrowser.listingCurrent }
            val initial = vm.state.value.filesystemBrowser
            check(initial.listingVersion == 2 && initial.entries.size == total)
            val criteria = DirectoryProjectionCriteria("zip", "Files", "Name", true, false, emptySet(), null, null, null, null)
            vm.onEvent(BkxHomeEvent.SetFilesystemProjection(initial.requestId, root, initial.showHidden, requireNotNull(criteria.wire()), criteria))
            waitUntil(15000) { vm.state.value.filesystemBrowser.let { it.localProjectionComplete || it.error != null } }
            val result = vm.state.value.filesystemBrowser
            check(result.localProjectionComplete) { result.error.orEmpty() }
            check(projectedRequests == 1 && rawRequests == listOf(0 to 64, 64 to 64, 128 to 64))
            check(result.listingTotal == 66 && result.entries.size == 66)
            check(result.entries.first().name == "item-130.zip" && result.entries.last().name == "item-000.zip")
            check(result.entries.all { it.name.endsWith(".zip") })
        } finally { vm.onEvent(BkxHomeEvent.CloseFilesystemBrowser); advanceUntilIdle(); directory.deleteRecursively() }
    }

    @Test fun legacyProjectionUsesBoundedRawPagesAndReplaysLocalIndex() = runTest(dispatcher) {
        val root = "/storage/emulated/0/legacy"
        val total = 4161
        val rawRequests = mutableListOf<Pair<Int, Int>>()
        val fallback = FakeBackendPort()
        val backend = object : BackendPort by fallback {
            override suspend fun submit(request: BridgeRequestEnvelope, files: BridgeRequestFiles): BackendSubmission {
                var summary = "OK"
                var artifacts = emptyList<BridgeArtifact>()
                if (request.operation == "filesystem.list") {
                    val offset = request.payload.getValue("offset").jsonPrimitive.int
                    val limit = request.payload.getValue("limit").jsonPrimitive.int
                    rawRequests.add(offset to limit)
                    check("directory_projection" !in request.payload)
                    artifacts = (offset until minOf(total, offset + limit)).map {
                        BridgeArtifact("file", "$root/item-${it.toString().padStart(5, '0')}.zip", sizeBytes = it.toLong())
                    }
                    val more = if (offset + artifacts.size < total) " More entries are available." else ""
                    summary = "Listed ${artifacts.size} of $total entries in $root.$more"
                }
                val result = BridgeResultEnvelope(BridgeJson.SUPPORTED_PROTOCOL_VERSION, request.requestId,
                    BridgeResultStatus.Success, summary, artifacts = artifacts)
                File(files.resultFilePath).apply { parentFile?.mkdirs(); writeText(BridgeJson.json.encodeToString(BridgeResultEnvelope.serializer(), result)) }
                return BackendSubmission(request.requestId, true, fallback.checkReadiness())
            }
            override suspend fun submitCancellableListing(request: BridgeRequestEnvelope, files: BridgeRequestFiles,
                superseded: () -> Boolean): BackendSubmission {
                check(!superseded())
                return submit(request, files)
            }
        }
        val directory = Files.createTempDirectory("bkx-legacy-projection-vm").toFile()
        val vm = BkxAppViewModel(backend, InMemoryRunSummaryStore(), InMemoryOperationStateStore(), InMemorySettingsStore(),
            requestBaseDirectoryPath = directory.absolutePath)
        try {
            advanceUntilIdle()
            vm.onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, root))
            waitUntil(15000) { vm.state.value.filesystemBrowser.listingCurrent }
            val initial = vm.state.value.filesystemBrowser
            check(initial.entries.size == 500 && initial.listingTotal == total)
            val criteria = DirectoryProjectionCriteria("zip", "Files", "Name", true, false, emptySet(), null, null, null, null)
            vm.onEvent(BkxHomeEvent.SetFilesystemProjection(initial.requestId, root, initial.showHidden, requireNotNull(criteria.wire()), criteria))
            waitUntil(60000) { vm.state.value.filesystemBrowser.let { it.localProjectionComplete || it.error != null } }
            val first = vm.state.value.filesystemBrowser
            check(first.localProjectionComplete) { first.error.orEmpty() }
            check(first.listingTotal == total && first.entries.size <= 500 && first.entries.first().name == "item-04160.zip")
            check(rawRequests.drop(1) == (0 until total step 64).map { it to 64 })
            val rawCount = rawRequests.size
            vm.onEvent(BkxHomeEvent.LoadFilesystemPage(requireNotNull(first.nextPageRequest())))
            waitUntil(15000) { vm.state.value.filesystemBrowser.let { it.listingCurrent && it.windowStart > 0 } }
            val second = vm.state.value.filesystemBrowser
            check(second.entries.first().name == "item-${(total - 1 - first.entries.size).toString().padStart(5, '0')}.zip")
            vm.onEvent(BkxHomeEvent.LoadFilesystemPage(requireNotNull(second.previousWindowRequest())))
            waitUntil(15000) { vm.state.value.filesystemBrowser.let { it.listingCurrent && it.windowStart == 0 } }
            check(vm.state.value.filesystemBrowser.entries == first.entries && rawRequests.size == rawCount)
            vm.onEvent(BkxHomeEvent.LoadFilesystemPage(requireNotNull(first.nextPageRequest())))
            advanceUntilIdle()
            check(vm.state.value.filesystemBrowser.windowStart == 0 && rawRequests.size == rawCount)
        } finally {
            vm.onEvent(BkxHomeEvent.CloseFilesystemBrowser)
            advanceUntilIdle()
            directory.deleteRecursively()
        }
    }

    private fun viewModel(
        backend: FakeBackendPort = FakeBackendPort(),
        runSummaryStore: InMemoryRunSummaryStore = InMemoryRunSummaryStore(),
        requestBaseDirectoryPath: String = Files.createTempDirectory("bkx-viewmodel-requests").toAbsolutePath().toString(),
    ) = BkxAppViewModel(
        backendPort = backend,
        runSummaryStore = runSummaryStore,
        operationStateStore = InMemoryOperationStateStore(),
        settingsStore = InMemorySettingsStore(),
        requestBaseDirectoryPath = requestBaseDirectoryPath,
    )
}
