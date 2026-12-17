package com.mikeyphw.bkx.android.contracts

import com.mikeyphw.bkx.android.app.BkxHomeUiState
import com.mikeyphw.bkx.android.app.BkxProductAction
import com.mikeyphw.bkx.android.app.actionGate
import com.mikeyphw.bkx.android.app.activeBackupReview
import com.mikeyphw.bkx.android.core.backup.BackupEngineKind
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupPlanPreview
import com.mikeyphw.bkx.android.core.backup.BackupPlanningUiState
import com.mikeyphw.bkx.android.app.uiTruthSurface
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.drive.GoogleDriveConnectionStatus
import com.mikeyphw.bkx.android.core.drive.GoogleDriveRemoteReadiness
import com.mikeyphw.bkx.android.core.drive.GoogleDriveUiState
import com.mikeyphw.bkx.android.core.operations.ActiveOperation
import com.mikeyphw.bkx.android.core.operations.ActiveOperationStatus
import com.mikeyphw.bkx.android.core.operations.OperationRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiTruthfulnessAccessibilityContractTest {
    private val appRoot = locateAppRoot()
    private val repositoryRoot = locateRepositoryRoot(appRoot)
    private val mainRoot = File(appRoot, "src/main/java/com/mikeyphw/bkx/android")
    private val resources = File(appRoot, "src/main/res/values/bkx_product_copy.xml").readText()
    private val components = File(mainRoot, "app/ui/components/BkxComponents.kt").readText()
    private val verification = File(repositoryRoot, "build-logic/android-verification.gradle.kts").readText()

    private fun locateAppRoot(): File =
        generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Unable to locate BKX Android app root from ${File(".").canonicalPath}")

    private fun locateRepositoryRoot(appRoot: File): File =
        generateSequence(appRoot.canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "go.mod").isFile && File(it, "build-logic/android-verification.gradle.kts").isFile }
            ?: error("Unable to locate BKX repository root from ${appRoot.canonicalPath}")

    @Test
    fun readyCopyRequiresVerifiedBackendReadiness() {
        val checking = BkxHomeUiState(readiness = BackendReadiness.Checking)
        assertFalse(checking.uiTruthSurface().engine.verified)
        assertFalse(checking.actionGate(BkxProductAction.StartBackup).allowed)

        val ready = BkxHomeUiState(
            readiness = BackendReadiness.Ready(
                backendVersion = "1.0.0",
                bridgeProtocolVersion = 1,
                capabilities = setOf("backup.create"),
            ),
        )
        assertTrue(ready.uiTruthSurface().engine.verified)
        assertTrue(ready.actionGate(BkxProductAction.StartBackup).allowed)
    }

    @Test
    fun backupReviewAndStartIgnoreOnlyPassiveNavigationAndCatalogQueries() {
        val ready = BkxHomeUiState(
            readiness = BackendReadiness.Ready(
                backendVersion = "1.0.0", bridgeProtocolVersion = 1,
                capabilities = setOf("backup.create"),
            ),
        )
        fun active(operation: String, status: ActiveOperationStatus = ActiveOperationStatus.Running,
            effective: String = operation) = ActiveOperation(
            requestId = "gate-test", operation = operation, effectiveOperation = effective,
            status = status, startedAtEpochMillis = 1,
        )
        fun state(vararg operations: ActiveOperation) = ready.copy(operationRuntime = OperationRuntimeState(
            activeOperations = operations.mapIndexed { index, op ->
                val id = "gate-test-$index"
                id to op.copy(requestId = id, reconnectToken = id)
            }.toMap(),
        ))
        val actions = listOf(BkxProductAction.ReviewBackup, BkxProductAction.StartBackup)
        val queries = listOf("filesystem.list", "filesystem.stat", "storage.locations",
            "storage.privileged_mounts", "archive.list", "jobs.list", "runs.list",
            "repositories.list", "snapshots.list", "schedules.list")
        for (action in actions) {
            for (query in queries) {
                for (status in listOf(ActiveOperationStatus.Queued, ActiveOperationStatus.Running, ActiveOperationStatus.Cancelling)) {
                    val browsing = state(active(query, status))
                    assertTrue("$action blocked by $query ($status)", browsing.actionGate(action).allowed)
                    assertTrue("Read-only work must still appear in activity", browsing.operationRuntime.hasActiveWork)
                }
            }
            for (operation in listOf("backup.plan", "backup.create", "backup.snapshot", "restore.extract",
                "archive.verify", "transfer.run", "filesystem.mkdir", "jobs.run", "runs.replay",
                "repository.prune", "unknown")) {
                val gate = state(active("filesystem.list"), active(operation)).actionGate(action)
                assertFalse("$action admitted alongside $operation", gate.allowed)
                assertEquals("operation_busy", gate.reasonCode)
                assertTrue(gate.message.orEmpty().contains(operation))
            }
            assertFalse(state(active("filesystem.list", effective = "backup.create")).actionGate(action).allowed)
            assertTrue(state(active("backup.create", ActiveOperationStatus.Success)).actionGate(action).allowed)
        }
        // Other product gates retain their existing, conservative behavior.
        assertFalse(state(active("filesystem.list")).actionGate(BkxProductAction.ExecuteRestore).allowed)
    }

    @Test
    fun reviewOwnRequestIsProgressNotAnOperationConflict() {
        val ready = BkxHomeUiState(
            readiness = BackendReadiness.Ready("1.0.0", 1, capabilities = setOf("backup.create")),
        )
        val actions = listOf(BkxProductAction.ReviewBackup, BkxProductAction.StartBackup)
        fun active(id: String, operation: String, status: ActiveOperationStatus = ActiveOperationStatus.Running) =
            ActiveOperation(requestId = id, operation = operation, status = status, startedAtEpochMillis = 1)
        for ((engine, operation) in listOf(BackupEngineKind.Bakery to "backup.plan", BackupEngineKind.Restic to "backup.snapshot")) {
            val draft = BackupPlanDraft(engine = engine)
            val pending = ready.copy(backupPlanning = BackupPlanningUiState(draft = draft, planRequestId = "own-review"))
            for (action in actions) {
                assertEquals("backup_review_in_progress", pending.actionGate(action).reasonCode)
                for (status in listOf(ActiveOperationStatus.Queued, ActiveOperationStatus.Running, ActiveOperationStatus.Cancelling)) {
                    val own = active("own-review", operation, status)
                    val reviewing = pending.copy(operationRuntime = OperationRuntimeState(activeOperations = mapOf(own.requestId to own)))
                    assertEquals(own, reviewing.activeBackupReview())
                    val gate = reviewing.actionGate(action)
                    assertFalse(gate.allowed)
                    assertEquals("backup_review_in_progress", gate.reasonCode)
                    val other = active("another", "backup.create")
                    val conflicting = reviewing.copy(operationRuntime = reviewing.operationRuntime.copy(activeOperations = mapOf(own.requestId to own, other.requestId to other)))
                    assertEquals("operation_busy", conflicting.actionGate(action).reasonCode)
                    assertTrue(conflicting.actionGate(action).message.orEmpty().contains("backup.create"))
                    val unrelated = reviewing.copy(backupPlanning = BackupPlanningUiState(draft = draft))
                    assertEquals("operation_busy", unrelated.actionGate(action).reasonCode)
                }
                val terminal = active("own-review", operation, ActiveOperationStatus.Success)
                val preview = BackupPlanPreview("own-review", "token", draft.fingerprint())
                val completed = pending.copy(
                    operationRuntime = OperationRuntimeState(activeOperations = mapOf(terminal.requestId to terminal)),
                    backupPlanning = BackupPlanningUiState.withPreview(draft, preview),
                )
                assertTrue(completed.actionGate(action).allowed)
                assertTrue(ready.copy(backupPlanning = BackupPlanningUiState(draft = draft)).actionGate(action).allowed)
            }
        }
    }

    @Test
    fun driveConnectedLabelRequiresManagedRemoteReadiness() {
        val authorizedButNoRemote = BkxHomeUiState(
            googleDrive = GoogleDriveUiState(
                status = GoogleDriveConnectionStatus.Connected,
                remoteReadiness = GoogleDriveRemoteReadiness.MissingManagedRemote,
            ),
        )
        assertFalse(authorizedButNoRemote.googleDrive.connected)
        assertFalse(authorizedButNoRemote.uiTruthSurface().googleDrive.verified)
        assertTrue(authorizedButNoRemote.uiTruthSurface().googleDrive.badge == "ATTENTION")
    }

    @Test
    fun productCopyIsResourceBackedForAuditedTruthAndAccessibilityMessages() {
        listOf(
            "bkx_truth_engine_verified",
            "bkx_truth_drive_verified",
            "bkx_gate_backend_unverified",
            "bkx_gate_operation_busy",
            "bkx_a11y_progress_updated",
        ).forEach { token -> assertTrue("Missing localized copy token $token", resources.contains(token)) }
    }

    @Test
    fun sharedComponentsExposeAccessibilitySemanticsAndLiveRegions() {
        assertTrue(components.contains("heading()"))
        assertTrue(components.contains("LiveRegionMode.Polite"))
        assertTrue(components.contains("progressBarRangeInfo"))
        assertTrue(components.contains("stateDescription"))
        assertTrue(components.contains("contentDescription"))
    }

    @Test
    fun overlayGateTaskIsRegistered() {
        assertTrue(verification.contains("verifyBkxUiTruthfulnessAccessibilityProductCopySeal"))
        assertTrue(verification.contains("UiTruthfulnessAccessibilityContractTest"))
    }
}
