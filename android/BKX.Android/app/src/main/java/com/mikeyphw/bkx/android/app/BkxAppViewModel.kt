package com.mikeyphw.bkx.android.app

import com.mikeyphw.bkx.android.core.files.StorageCatalogEntry
import com.mikeyphw.bkx.android.core.files.StorageLibrary
import com.mikeyphw.bkx.android.core.files.StorageLibraryStore
import com.mikeyphw.bkx.android.core.files.StorageLibraryPolicy
import com.mikeyphw.bkx.android.core.files.StorageReferenceRecovery
import com.mikeyphw.bkx.android.core.files.StorageLocationRef
import com.mikeyphw.bkx.android.core.files.StorageHistoryRequest
import com.mikeyphw.bkx.android.core.files.StorageNavigationHistory
import com.mikeyphw.bkx.android.core.files.LocationStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.mikeyphw.bkx.android.core.files.MAX_PROVIDER_STAGED_BYTES
import com.mikeyphw.bkx.android.core.files.ProviderDestinationPort
import com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection
import com.mikeyphw.bkx.android.core.files.ProviderReadSelection
import com.mikeyphw.bkx.android.core.files.ProviderStagedItem
import com.mikeyphw.bkx.android.core.files.UserSelectionKind
import com.mikeyphw.bkx.android.core.files.UriGrantState
import com.mikeyphw.bkx.android.core.backup.MAX_BACKUP_SOURCES

import android.content.Intent
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mikeyphw.bkx.android.app.navigation.BackendToolState
import com.mikeyphw.bkx.android.app.navigation.BkxRouteKey
import com.mikeyphw.bkx.android.app.navigation.BkxResponseBinding
import com.mikeyphw.bkx.android.app.navigation.BkxDeepLinkCodec
import com.mikeyphw.bkx.android.app.navigation.BkxBoundEntityKind
import com.mikeyphw.bkx.android.app.navigation.ArchiveDetailSection
import com.mikeyphw.bkx.android.app.navigation.BackupRoute
import com.mikeyphw.bkx.android.app.navigation.BkxDestination
import com.mikeyphw.bkx.android.app.navigation.MoreRoute
import com.mikeyphw.bkx.android.app.navigation.ScreenStatus
import com.mikeyphw.bkx.android.app.runtime.BkxApplicationRuntime
import com.mikeyphw.bkx.android.app.runtime.BkxStartupIngress
import com.mikeyphw.bkx.android.app.runtime.BkxOperationCoordinator
import com.mikeyphw.bkx.android.app.drive.GoogleDriveAuthorizationManager
import com.mikeyphw.bkx.android.app.drive.GoogleDriveAuthorizationOutcome
import com.mikeyphw.bkx.android.app.runtime.BkxOperationCoordinator.OperationOutcome
import com.mikeyphw.bkx.android.core.archives.ArchiveBrowsePage
import com.mikeyphw.bkx.android.core.archives.ArchiveBrowsePageRequest
import com.mikeyphw.bkx.android.core.archives.ArchiveEntrySummary
import com.mikeyphw.bkx.android.core.archives.ArchiveEntryType
import com.mikeyphw.bkx.android.core.archives.ArchiveInfoSummary
import com.mikeyphw.bkx.android.core.archives.ArchiveListItem
import com.mikeyphw.bkx.android.core.archives.ArchiveLocation
import com.mikeyphw.bkx.android.core.archives.ArchiveReadOnlyUiState
import com.mikeyphw.bkx.android.core.archives.ArchiveRequestBuilder
import com.mikeyphw.bkx.android.core.archives.ArchiveWorkflowUiState
import com.mikeyphw.bkx.android.core.archives.toArchiveVerificationUiState
import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.backup.BackupSourceKind
import com.mikeyphw.bkx.android.core.backup.BackupPlanPreview
import com.mikeyphw.bkx.android.core.backup.BackupPlanWarning
import com.mikeyphw.bkx.android.core.backup.BackupPlanningUiState
import com.mikeyphw.bkx.android.core.backup.BackupRequestBuilder
import com.mikeyphw.bkx.android.core.backup.BackupVerificationExpectation
import com.mikeyphw.bkx.android.core.backup.BackupWarningSeverity
import com.mikeyphw.bkx.android.core.backup.ChrootBackupDomain
import com.mikeyphw.bkx.android.core.backup.BackupEngineKind
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlBridgePort
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlChrootRecord
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlExportPreview
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlReadiness
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlReadinessPort
import com.mikeyphw.bkx.android.app.chrootctl.ChrootctlExportCoordinator
import com.mikeyphw.bkx.android.app.chrootctl.ChrootctlImportCoordinator
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlImportPlan
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlImportPreview
import com.mikeyphw.bkx.android.core.backend.BackendPort
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeProgressEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.drive.GoogleDriveConnectionStatus
import com.mikeyphw.bkx.android.core.drive.GoogleDriveRcloneConfig
import com.mikeyphw.bkx.android.core.drive.GoogleDriveRemoteReadiness
import com.mikeyphw.bkx.android.core.drive.userMessage
import com.mikeyphw.bkx.android.core.drive.GoogleDriveUiState
import com.mikeyphw.bkx.android.core.files.FilesystemPaginationPolicy
import com.mikeyphw.bkx.android.core.files.DirectoryProjectionCriteria
import com.mikeyphw.bkx.android.core.files.LegacyDirectoryProjection
import com.mikeyphw.bkx.android.core.files.LegacyDirectoryLedger
import com.mikeyphw.bkx.android.core.files.StoragePathIdentity
import com.mikeyphw.bkx.android.core.files.FilesystemPageRequest
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.core.files.EditorStorageSelection
import com.mikeyphw.bkx.android.core.files.PickerProviderKind
import com.mikeyphw.bkx.android.core.files.StoragePickerPolicy
import com.mikeyphw.bkx.android.core.jobs.SavedJob
import com.mikeyphw.bkx.android.core.jobs.ChrootctlSavedJobContract
import com.mikeyphw.bkx.android.core.jobs.SavedJobBridgeCodec
import com.mikeyphw.bkx.android.core.jobs.SavedJobDraft
import com.mikeyphw.bkx.android.core.jobs.SavedJobRequestBuilder
import com.mikeyphw.bkx.android.core.jobs.SavedJobScheduleBridgeCodec
import com.mikeyphw.bkx.android.core.jobs.SavedJobScheduleDefinition
import com.mikeyphw.bkx.android.core.jobs.SavedJobScheduleRequestBuilder
import com.mikeyphw.bkx.android.core.files.ProviderStagingPort
import com.mikeyphw.bkx.android.core.operations.OperationClassifier
import com.mikeyphw.bkx.android.core.operations.OperationFailureMapper
import com.mikeyphw.bkx.android.core.operations.OperationFailureKind
import com.mikeyphw.bkx.android.core.operations.OperationFailureUiState
import com.mikeyphw.bkx.android.core.operations.OperationProgressTracker
import com.mikeyphw.bkx.android.core.operations.OperationReconnectSnapshot
import com.mikeyphw.bkx.android.core.operations.OperationResultUiState
import com.mikeyphw.bkx.android.core.operations.OperationRuntimeState
import com.mikeyphw.bkx.android.core.operations.OperationStateStore
import com.mikeyphw.bkx.android.core.operations.toOperationResultUiState
import com.mikeyphw.bkx.android.core.restore.RestoreDestinationSelection
import com.mikeyphw.bkx.android.core.restore.RestoreDraft
import com.mikeyphw.bkx.android.core.restore.RestoreExtractionConfirmation
import com.mikeyphw.bkx.android.core.restore.RestorePreviewSummary
import com.mikeyphw.bkx.android.core.restore.RestoreRequestBuilder
import com.mikeyphw.bkx.android.core.restore.RestoreUiState
import com.mikeyphw.bkx.android.core.restore.toRestorePreviewSummary
import com.mikeyphw.bkx.android.core.repositories.RepositoryBridgeCodec
import com.mikeyphw.bkx.android.core.repositories.RepositoryCreateSpec
import com.mikeyphw.bkx.android.core.repositories.RepositoryDefinition
import com.mikeyphw.bkx.android.core.repositories.RepositoryRequestBuilder
import com.mikeyphw.bkx.android.core.repositories.RetentionPolicy
import com.mikeyphw.bkx.android.core.repositories.SnapshotBridgeCodec
import com.mikeyphw.bkx.android.core.repositories.SnapshotDescriptor
import com.mikeyphw.bkx.android.core.repositories.SnapshotOverwriteMode
import com.mikeyphw.bkx.android.core.restore.RestoreDestinationPolicy
import com.mikeyphw.bkx.android.core.runs.RunHistoryBridgeCodec
import com.mikeyphw.bkx.android.core.runs.RunHistoryRequestBuilder
import com.mikeyphw.bkx.android.core.runs.RunSummary
import com.mikeyphw.bkx.android.core.runs.RunSummaryStore
import com.mikeyphw.bkx.android.core.settings.BkxSettings
import com.mikeyphw.bkx.android.core.settings.SettingsStore
import com.mikeyphw.bkx.android.core.transfer.TransferEndpoint
import com.mikeyphw.bkx.android.core.transfer.TransferPreviewSummary
import com.mikeyphw.bkx.android.core.transfer.TransferRequestBuilder
import com.mikeyphw.bkx.android.core.transfer.toTransferPreviewSummary
import com.mikeyphw.bkx.android.core.transfer.TransferTopologyDraft
import com.mikeyphw.bkx.android.core.transfer.TransferUiState
import com.mikeyphw.bkx.android.core.transfer.toTransferResultUiState
import com.mikeyphw.bkx.android.core.usecase.CheckBackendReadinessUseCase
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class OperationFeedbackKey(
    val destination: BkxDestination,
    val requestId: String,
)

data class OperationSurfaceFeedback(
    val requestId: String,
    val operation: String,
    val startedAtEpochMillis: Long,
    val result: OperationResultUiState = OperationResultUiState.NotStarted,
    val completedAtEpochMillis: Long? = null,
)

data class BkxUiMessage(
    val id: Long,
    val text: String,
)


data class ChrootImportUiState(
    val sourceLocation: String = "",
    val requestedName: String = "",
    val conflict: String = "rename",
    val strategy: String = "auto",
    val allowLegacyMetadata: Boolean = false,
    val loading: Boolean = false,
    val progressMessage: String? = null,
    val preview: ChrootctlImportPreview? = null,
    val confirmationArmed: Boolean = false,
    val resultMessage: String? = null,
    val retainedStagingId: String? = null,
    val error: String? = null,
)

data class BkxHomeUiState(
    val title: String = "BKX",
    val readiness: BackendReadiness = BackendReadiness.Checking,
    val isRefreshing: Boolean = false,
    val selectedDestination: BkxDestination = BkxDestination.Home,
    val destinations: List<BkxDestination> = BkxDestination.entries,
    val backupRoute: BackupRoute = BackupRoute.Overview,
    val savedJobs: SavedJobsUiState = SavedJobsUiState(),
    val repositories: RepositoriesUiState = RepositoriesUiState(),
    val snapshots: SnapshotsUiState = SnapshotsUiState(),
    val archiveDetailSection: ArchiveDetailSection = ArchiveDetailSection.Overview,
    val moreRoute: MoreRoute = MoreRoute.Overview,
    val routeGeneration: Long = 0L,
    val recentRuns: List<RunSummary> = emptyList(),
    val backupPlanning: BackupPlanningUiState = BackupPlanningUiState(),
    val archiveReadOnly: ArchiveReadOnlyUiState = ArchiveReadOnlyUiState(),
    val restore: RestoreUiState = RestoreUiState(),
    val transfer: TransferUiState = TransferUiState(),
    val operationRuntime: OperationRuntimeState = OperationRuntimeState(),
    val operationResult: OperationResultUiState = OperationResultUiState.NotStarted,
    val operationFeedbackByRequest: Map<OperationFeedbackKey, OperationSurfaceFeedback> = emptyMap(),
    val operationFeedback: Map<BkxDestination, OperationSurfaceFeedback> = emptyMap(),
    val uiMessage: BkxUiMessage? = null,
    val filesystemBrowser: FilesystemBrowserUiState = FilesystemBrowserUiState(),
    val storageLibrary: StorageLibrary = StorageLibrary(),
    val storageLibraryReady: Boolean = false,
    val storageLibraryError: String? = null,
    val editorStorageSelection: EditorStorageSelection? = null,
    val providerImportInProgress: Boolean = false,
    val providerImportMessage: String? = null,
    val googleDrive: GoogleDriveUiState = GoogleDriveUiState(),
    val settings: BkxSettings = BkxSettings(),
    val chrootctlReadiness: ChrootctlReadiness? = null,
    val chrootctlInventory: List<ChrootctlChrootRecord> = emptyList(),
    val chrootctlLoading: Boolean = false,
    val chrootctlMessage: String? = null,
    val chrootImport: ChrootImportUiState = ChrootImportUiState(),
) {
    val backendToolState: BackendToolState = BackendToolState(
        readiness = readiness,
        runtimeLabel = when (val ready = readiness as? BackendReadiness.Ready) {
            null -> "Embedded BKX"
            else -> if (ready.isRoot) "Embedded BKX · root" else "Embedded BKX · app privileges"
        },
        protocolVersion = BridgeJson.SUPPORTED_PROTOCOL_VERSION,
        bkxVersion = (readiness as? BackendReadiness.Ready)?.backendVersion,
        capabilities = (readiness as? BackendReadiness.Ready)?.capabilities?.sorted().orEmpty(),
    )

    val currentRouteKey: BkxRouteKey get() = BkxRouteKey.from(selectedDestination, backupRoute, archiveDetailSection, moreRoute)
    val rootAvailable: Boolean get() = (readiness as? BackendReadiness.Ready)?.isRoot == true
    val activeOperationCount: Int get() = operationRuntime.activeWork().size

    /** Derived from canonical feature state; never independently mutated. */
    fun screenStatus(destination: BkxDestination): ScreenStatus = when (destination) {
        BkxDestination.Home -> when (readiness) {
            BackendReadiness.Checking -> ScreenStatus.Loading
            is BackendReadiness.Ready -> ScreenStatus.Content
            else -> ScreenStatus.Error(readiness.title, readiness.message)
        }
        BkxDestination.Backup -> ScreenStatus.Content
        BkxDestination.Archives -> when (val archiveState = archiveReadOnly.listState) {
            ArchiveWorkflowUiState.Idle -> ScreenStatus.Empty("Open Archives to load indexed backups.")
            ArchiveWorkflowUiState.Loading -> ScreenStatus.Loading
            is ArchiveWorkflowUiState.Content -> if (archiveState.value.isEmpty()) {
                ScreenStatus.Empty("No BKX archives have been indexed yet.")
            } else {
                ScreenStatus.Content
            }
            is ArchiveWorkflowUiState.Failed -> ScreenStatus.Error("Could not load archives", archiveState.summary)
        }
        BkxDestination.Activity -> if (recentRuns.isEmpty() && operationRuntime.activeOperations.isEmpty()) {
            ScreenStatus.Empty("No backup, restore, verification, or transfer activity yet.")
        } else {
            ScreenStatus.Content
        }
        BkxDestination.More -> ScreenStatus.Content
    }
}

sealed interface BkxHomeEvent {
    data object RefreshBackend : BkxHomeEvent
    data object RevalidateCapabilities : BkxHomeEvent
    data object RefreshRuns : BkxHomeEvent
    data class SelectDestination(val destination: BkxDestination) : BkxHomeEvent
    data class ShowArchiveSection(val section: ArchiveDetailSection) : BkxHomeEvent
    data object CloseArchiveDetails : BkxHomeEvent
    data class OpenMoreRoute(val route: MoreRoute) : BkxHomeEvent
    data object CloseMoreRoute : BkxHomeEvent

    data class OpenBackupRoute(val route: BackupRoute) : BkxHomeEvent
    data object RefreshSavedJobs : BkxHomeEvent
    data object RefreshRepositories : BkxHomeEvent
    data class CreateSavedJob(val draft: SavedJobDraft) : BkxHomeEvent
    data class UpdateSavedJob(val jobId: String, val expectedRevision: Long, val draft: SavedJobDraft) : BkxHomeEvent
    data class CloneSavedJob(val sourceJobId: String, val targetJobId: String, val name: String) : BkxHomeEvent
    data class DeleteSavedJob(val jobId: String) : BkxHomeEvent
    data class PlanSavedJob(val jobId: String) : BkxHomeEvent
    data class RunSavedJob(val jobId: String) : BkxHomeEvent
    data class ReplayRun(val runId: String, val jobId: String? = null) : BkxHomeEvent
    data object RefreshSavedJobSchedules : BkxHomeEvent
    data class PutSavedJobSchedule(val schedule: SavedJobScheduleDefinition) : BkxHomeEvent
    data class SetSavedJobScheduleEnabled(val scheduleId: String, val enabled: Boolean) : BkxHomeEvent
    data class DeleteSavedJobSchedule(val scheduleId: String) : BkxHomeEvent
    data class AddRepository(val spec: RepositoryCreateSpec) : BkxHomeEvent
    data class InitializeRepository(val repositoryId: String) : BkxHomeEvent
    data class CheckRepository(val repositoryId: String) : BkxHomeEvent
    data class PreviewRepositoryPrune(val repositoryId: String) : BkxHomeEvent
    data class PruneRepository(val repositoryId: String) : BkxHomeEvent
    data class SetRepositoryRetention(val repositoryId: String, val policy: RetentionPolicy) : BkxHomeEvent
    data class PreviewRetentionApply(val repositoryId: String) : BkxHomeEvent
    data class ApplyRetention(val repositoryId: String) : BkxHomeEvent
    data class RemoveRepository(val repositoryId: String) : BkxHomeEvent

    data class SelectSnapshotRepository(val repositoryId: String) : BkxHomeEvent
    data object RefreshSnapshots : BkxHomeEvent
    data class SelectSnapshot(val snapshot: SnapshotDescriptor) : BkxHomeEvent
    data class BrowseSnapshotPath(val path: String) : BkxHomeEvent
    data class ToggleSnapshotRestorePath(val path: String) : BkxHomeEvent
    data object ClearSnapshotRestorePaths : BkxHomeEvent
    data class SetSnapshotRestoreTarget(val path: String) : BkxHomeEvent
    data class SetSnapshotOverwriteMode(val mode: SnapshotOverwriteMode) : BkxHomeEvent
    data object CompareSnapshotWithPrevious : BkxHomeEvent
    data object PreviewSnapshotRestore : BkxHomeEvent
    data object ExecuteSnapshotRestore : BkxHomeEvent
    data class ForgetSnapshot(val snapshotId: String) : BkxHomeEvent

    data class UpdateBackupDraft(val draft: BackupPlanDraft) : BkxHomeEvent
    data object RefreshChrootctlSources : BkxHomeEvent
    data class SelectChrootBackupSource(val name: String) : BkxHomeEvent
    data class ApplyBackupPlanPreview(val preview: BackupPlanPreview, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data object RequestBackupPlan : BkxHomeEvent
    data object CreateBackup : BkxHomeEvent
    data object SaveChrootExportJob : BkxHomeEvent
    data class SetChrootImportSource(val location: String) : BkxHomeEvent
    data class SetChrootImportName(val name: String) : BkxHomeEvent
    data class SetChrootImportConflict(val conflict: String) : BkxHomeEvent
    data class SetChrootImportStrategy(val strategy: String) : BkxHomeEvent
    data class SetChrootImportLegacyAllowed(val allowed: Boolean) : BkxHomeEvent
    data object PreviewChrootImport : BkxHomeEvent
    data object ArmChrootImportConfirmation : BkxHomeEvent
    data object ExecuteChrootImport : BkxHomeEvent
    data object CleanupChrootImportStaging : BkxHomeEvent

    data class SelectArchive(val archive: ArchiveLocation) : BkxHomeEvent
    data class ApplyArchiveList(val archives: List<ArchiveListItem>) : BkxHomeEvent
    data class ApplyArchiveInfo(val info: ArchiveInfoSummary, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data class ApplyArchiveBrowsePage(val page: ArchiveBrowsePage, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data class ApplyArchiveVerification(val result: BridgeResultEnvelope, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data object RefreshArchives : BkxHomeEvent
    data class LoadArchiveDetails(val archive: ArchiveLocation) : BkxHomeEvent
    data class BrowseArchive(val archive: ArchiveLocation, val pageToken: String? = null) : BkxHomeEvent
    data class VerifyArchive(val archive: ArchiveLocation) : BkxHomeEvent
    data class PrepareRestore(val archive: ArchiveLocation) : BkxHomeEvent

    data class UpdateRestoreDraft(val draft: RestoreDraft) : BkxHomeEvent
    data class ApplyRestorePreview(val preview: RestorePreviewSummary, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data class ConfirmRestoreExtraction(val confirmation: RestoreExtractionConfirmation) : BkxHomeEvent
    data object RequestRestorePreview : BkxHomeEvent
    data object ExecuteRestore : BkxHomeEvent

    data class UpdateTransferDraft(val draft: TransferTopologyDraft) : BkxHomeEvent
    data class ApplyTransferPreview(val preview: TransferPreviewSummary, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data class ApplyTransferResult(val result: BridgeResultEnvelope, val binding: BkxResponseBinding? = null) : BkxHomeEvent
    data object RequestTransferPreview : BkxHomeEvent
    data object RunTransfer : BkxHomeEvent

    data class OpenFilesystemBrowser(val target: FilesystemSelectionTarget, val initialPath: String, val editorKey: String? = null) : BkxHomeEvent
    data class CompleteFilesystemProviderSelection(val requestId: String, val kind: PickerProviderKind, val uri: String) : BkxHomeEvent
    data class CompleteFilesystemProviderBatch(val requestId: String, val kind: PickerProviderKind, val uris: List<String>, val flags: Int) : BkxHomeEvent
    data class AddBackupSource(val source: BackupSourceSelection) : BkxHomeEvent
    data class RemoveBackupSource(val identity: String) : BkxHomeEvent
    data class StageStreamingArchive(val archive: ArchiveLocation) : BkxHomeEvent
    data object StageStreamingBackupSources : BkxHomeEvent
    data class FilesystemPickerError(val requestId: String, val message: String) : BkxHomeEvent
    data class ConsumeEditorStorageSelection(val ownerKey: String) : BkxHomeEvent
    data class RefreshStorageVolumes(val requestId: String) : BkxHomeEvent
    data class RefreshStorageReferences(val requestId: String) : BkxHomeEvent
    data class StorageReferenceRecoveryError(val requestId: String) : BkxHomeEvent
    data object LoadMoreFilesystemEntries : BkxHomeEvent
    data class LoadFilesystemPage(val page: FilesystemPageRequest) : BkxHomeEvent
    data class SetFilesystemProjection(val requestId: String, val path: String, val showHidden: Boolean, val projection: String, val criteria: DirectoryProjectionCriteria? = null) : BkxHomeEvent
    data class PauseFilesystemProjection(val requestId: String, val snapshotId: String) : BkxHomeEvent
    data class ResumeFilesystemProjection(val requestId: String, val snapshotId: String) : BkxHomeEvent
    data class PauseFilesystemPage(val page: FilesystemPageRequest) : BkxHomeEvent
    data class NavigateFilesystem(val path: String) : BkxHomeEvent
    data class NavigateFilesystemHistory(val request: StorageHistoryRequest) : BkxHomeEvent
    data class CreateFilesystemFolder(val name: String) : BkxHomeEvent
    data object ToggleFilesystemHidden : BkxHomeEvent
    data class SelectNativeBackupBatch(val batch: com.mikeyphw.bkx.android.core.files.NativeBackupBatch) : BkxHomeEvent
    data class SelectFilesystemPath(val path: String, val isDirectory: Boolean) : BkxHomeEvent
    data object CloseFilesystemBrowser : BkxHomeEvent
    data class OpenStorageLocation(val requestId: String, val ref: StorageLocationRef) : BkxHomeEvent
    data class PinStorageLocation(val requestId: String, val providerUri: String? = null, val replace: StorageLocationRef? = null, val expectedRef: StorageLocationRef? = null) : BkxHomeEvent
    data class ReauthorizeStorageLocation(val requestId: String, val ref: StorageLocationRef, val kind: PickerProviderKind,
        val uris: List<String>, val flags: Int) : BkxHomeEvent
    data class RemoveStorageFavorite(val requestId: String, val ref: StorageLocationRef) : BkxHomeEvent
    data class ForgetStorageVisit(val requestId: String, val ref: StorageLocationRef) : BkxHomeEvent
    data class ClearStorageVisits(val requestId: String) : BkxHomeEvent
    data class ImportProviderBackupTree(val uri: String) : BkxHomeEvent
    data class ImportProviderArchive(val uri: String) : BkxHomeEvent
    data class ImportProviderTransferTree(val uri: String) : BkxHomeEvent

    data object ConnectGoogleDrive : BkxHomeEvent
    data object RefreshGoogleDrive : BkxHomeEvent
    data object GoogleDriveConsentLaunched : BkxHomeEvent
    data class CompleteGoogleDriveAuthorization(val data: Intent?) : BkxHomeEvent
    data object DisconnectGoogleDrive : BkxHomeEvent

    data class UpdateSettings(val settings: BkxSettings) : BkxHomeEvent
    data class ConsumeUiMessage(val id: Long) : BkxHomeEvent

    data class TrackOperationStarted(
        val requestId: String,
        val operation: String,
        val startedAtEpochMillis: Long,
        val cancelFilePath: String? = null,
    ) : BkxHomeEvent
    data class ConsumeOperationProgress(val progress: BridgeProgressEnvelope, val observedAtEpochMillis: Long) : BkxHomeEvent
    data class ApplyOperationFailure(val requestId: String, val failure: OperationFailureUiState, val failedAtEpochMillis: Long) : BkxHomeEvent
    data class RequestOperationCancellation(val requestId: String, val cancelRequestId: String, val requestedAtEpochMillis: Long) : BkxHomeEvent
    data class SubmitOperationCancellation(
        val requestId: String,
        val cancelFilePath: String,
        val cancelRequestId: String,
        val requestedAtEpochMillis: Long,
    ) : BkxHomeEvent
    data class ReconnectOperations(val snapshot: OperationReconnectSnapshot) : BkxHomeEvent
    data class FocusActiveOperation(val requestId: String) : BkxHomeEvent
    data class OpenDeepLink(val uri: String) : BkxHomeEvent
}

class BkxAppViewModel(
    private val backendPort: BackendPort,
    private val runSummaryStore: RunSummaryStore,
    private val operationStateStore: OperationStateStore,
    private val settingsStore: SettingsStore,
    private val providerStagingPort: ProviderStagingPort? = null,
    private val providerDestinationPort: ProviderDestinationPort? = null,
    private val googleDriveAuthorizationManager: GoogleDriveAuthorizationManager? = null,
    private val archiveRootsProvider: (Boolean) -> List<String> = { emptyList() },
    private val requestBaseDirectoryPath: String = defaultRequestBaseDirectory(),
    private val applicationRuntime: BkxApplicationRuntime? = null,
    private val chrootctlReadinessPort: ChrootctlReadinessPort? = null,
    private val chrootctlBridgePort: ChrootctlBridgePort? = null,
    private val chrootctlExportCoordinator: ChrootctlExportCoordinator? = null,
    private val chrootctlImportCoordinator: ChrootctlImportCoordinator? = null,
    private val operationCoordinator: BkxOperationCoordinator = BkxOperationCoordinator(
        context = null,
        backendPort = backendPort,
        runSummaryStore = runSummaryStore,
        operationStateStore = operationStateStore,
        requestBaseDirectoryPath = requestBaseDirectoryPath,
        providerDestinationPort = providerDestinationPort,
    ),
    private val storageCatalogProvider: suspend (BackendReadiness) -> List<StorageCatalogEntry> = { emptyList() },
    private val storageLibraryStore: StorageLibraryStore? = null,
    private val pickerPreferenceStore: com.mikeyphw.bkx.android.core.files.PickerPreferenceStore? = null,
) : ViewModel() {
    private val checkBackendReadiness = CheckBackendReadinessUseCase(backendPort)
    private val operationProgressTracker = OperationProgressTracker()
    private val backupRequestBuilder = BackupRequestBuilder()
    private val archiveRequestBuilder = ArchiveRequestBuilder()
    private val restoreRequestBuilder = RestoreRequestBuilder()
    private val transferRequestBuilder = TransferRequestBuilder()
    private val savedJobRequestBuilder = SavedJobRequestBuilder
    private val savedJobScheduleRequestBuilder = SavedJobScheduleRequestBuilder
    private val repositoryRequestBuilder = RepositoryRequestBuilder
    private val requestSequence = AtomicLong(0L)
    private val readinessSequence = AtomicLong(0L)
    private val storageCatalogSequence = AtomicLong(0L)
    // Durable presentation preference; the store is optional in headless ViewModel tests.
    private var filesystemShowHiddenPreference = pickerPreferenceStore?.showHidden() ?: true
    private val filesystemPickerSequence = AtomicLong(0L)
    private val filesystemListingSequence = AtomicLong(0L)
    private var filesystemPresentationJob: Job? = null
    private var filesystemListingBindingId: String? = null
    private var filesystemAuthorizationCancel: (() -> Unit)? = null
    private var filesystemBasketValidationJob: Job? = null

    private class LegacyCapture(val criteria: DirectoryProjectionCriteria, val wire: String) {
        @Volatile var index: LegacyDirectoryProjection? = null
    }
    private var legacyCapture: LegacyCapture? = null
    private fun releaseLegacyCapture(job: Job? = filesystemPresentationJob) {
        val capture = legacyCapture ?: return
        legacyCapture = null
        // Never close an index while a cancelled background writer is using it,
        // and never wait for a sort or disk operation on the main dispatcher.
        // A paused local-page reader may still be unwinding even when the current
        // presentation slot is empty. close() takes the index monitor, so never
        // call it on the main thread (including a completed job callback).
        fun dispose() = Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
            runCatching { capture.index?.close() }
        })
        if (job != null) job.invokeOnCompletion { dispose() } else dispose()
    }

    // Called by the same ViewModel event paths that invalidate listing generations.
    private fun invalidateFilesystemListing(preserveLegacy: Boolean = false): Long {
        // Invalidate before calling any cancellation callback (which can run synchronously).
        val revision = filesystemListingSequence.incrementAndGet()
        val authorizationCancel = filesystemAuthorizationCancel
        filesystemAuthorizationCancel = null
        authorizationCancel?.invoke()
        filesystemBasketValidationJob?.cancel()
        filesystemBasketValidationJob = null
        if (_state.value.filesystemBrowser.basketVerificationPending || _state.value.filesystemBrowser.basketValidationError != null) {
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(basketVerificationPending = false, basketValidationError = null)) }
        }
        if (!preserveLegacy) releaseLegacyCapture()
        filesystemPresentationJob?.cancel()
        filesystemPresentationJob = null
        filesystemListingBindingId?.let {
            activeResponseBindings.remove(it)
            operationCoordinator.cancelFilesystemListing(it)
        }
        filesystemListingBindingId = null
        if (_state.value.filesystemBrowser.let { it.loadingPage != null || it.projectionLoading || it.projectionPaused || (!preserveLegacy && it.localProjectionComplete) })
            _state.update { current ->
                val old = current.filesystemBrowser
                current.copy(filesystemBrowser = old.copy(loadingPage = null, projectionLoading = false, projectionPaused = false,
                    localProjectionComplete = preserveLegacy && old.localProjectionComplete,
                    entries = if (!preserveLegacy && old.localProjectionComplete) emptyList() else old.entries,
                    listedPath = if (!preserveLegacy && old.localProjectionComplete) null else old.listedPath,
                    nextOffset = if (!preserveLegacy && old.localProjectionComplete) null else old.nextOffset))
            }
        return revision
    }

    override fun onCleared() {
        invalidateFilesystemListing()
        super.onCleared()
    }
    private val storageLibraryMutex = Mutex()
    private val storageLibraryEditSequence = AtomicLong(0L)
    private val messageSequence = AtomicLong(0L)
    private val routeSequence = AtomicLong(0L)
    private val activeResponseBindings = mutableMapOf<String, BkxResponseBinding>()
    private var nativeChrootPreview: ChrootctlExportPreview? = null
    private val _state = MutableStateFlow(BkxHomeUiState())
    val state: StateFlow<BkxHomeUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            operationCoordinator.runtimeState.collect { runtime ->
                _state.update { current ->
                    val focus = current.operationRuntime.focusedRequestId
                    current.copy(operationRuntime = if (focus == null) runtime else runtime.copy(focusedRequestId = focus))
                }
            }
        }
        viewModelScope.launch { applicationRuntime?.awaitReadyForExecution(BkxStartupIngress.InteractiveUi) }
        refreshBackend()
        // Startup is cache-first and lazy: only Home-critical state is hydrated here.
        // Feature catalogs are loaded when their destinations/routes are opened.
        publishCachedRuns()
        refreshOperations()
        refreshSettings()
    }

    fun onEvent(event: BkxHomeEvent) {
        when (event) {
            BkxHomeEvent.RefreshBackend -> refreshBackend()
            BkxHomeEvent.RevalidateCapabilities -> revalidateCapabilitiesAfterResume()
            BkxHomeEvent.RefreshRuns -> refreshRuns()
            is BkxHomeEvent.SelectDestination -> {
                navigate { current ->
                    current.copy(
                        selectedDestination = event.destination,
                        moreRoute = if (event.destination == BkxDestination.More) current.moreRoute else MoreRoute.Overview,
                    )
                }
                hydrateDestination(event.destination)
            }
            is BkxHomeEvent.ShowArchiveSection -> navigate { it.copy(archiveDetailSection = event.section) }
            BkxHomeEvent.CloseArchiveDetails -> navigate { current ->
                current.copy(
                    archiveReadOnly = current.archiveReadOnly.copy(
                        selectedArchive = null,
                        infoState = ArchiveWorkflowUiState.Idle,
                        browsePage = null,
                        verification = com.mikeyphw.bkx.android.core.archives.ArchiveVerificationUiState.NotStarted,
                    ),
                    restore = RestoreUiState(),
                    archiveDetailSection = ArchiveDetailSection.Overview,
                )
            }
            is BkxHomeEvent.OpenMoreRoute -> {
                navigate { it.copy(selectedDestination = BkxDestination.More, moreRoute = event.route) }
                hydrateMoreRoute(event.route)
            }
            BkxHomeEvent.CloseMoreRoute -> navigate { it.copy(moreRoute = MoreRoute.Overview) }

            is BkxHomeEvent.OpenBackupRoute -> {
                navigate { it.copy(selectedDestination = BkxDestination.Backup, backupRoute = event.route) }
                hydrateBackupRoute(event.route)
            }
            BkxHomeEvent.RefreshSavedJobs -> refreshSavedJobs()
            BkxHomeEvent.RefreshRepositories -> refreshRepositories()
            is BkxHomeEvent.CreateSavedJob -> createSavedJob(event.draft)
            is BkxHomeEvent.UpdateSavedJob -> updateSavedJob(event.jobId, event.expectedRevision, event.draft)
            is BkxHomeEvent.CloneSavedJob -> cloneSavedJob(event.sourceJobId, event.targetJobId, event.name)
            is BkxHomeEvent.DeleteSavedJob -> deleteSavedJob(event.jobId)
            is BkxHomeEvent.PlanSavedJob -> executeSavedJob(event.jobId, plan = true)
            is BkxHomeEvent.RunSavedJob -> executeSavedJob(event.jobId, plan = false)
            is BkxHomeEvent.ReplayRun -> replayRun(event.runId, event.jobId)
            BkxHomeEvent.RefreshSavedJobSchedules -> refreshSavedJobSchedules()
            is BkxHomeEvent.PutSavedJobSchedule -> putSavedJobSchedule(event.schedule)
            is BkxHomeEvent.SetSavedJobScheduleEnabled -> setSavedJobScheduleEnabled(event.scheduleId, event.enabled)
            is BkxHomeEvent.DeleteSavedJobSchedule -> deleteSavedJobSchedule(event.scheduleId)
            is BkxHomeEvent.AddRepository -> addRepository(event.spec)
            is BkxHomeEvent.InitializeRepository -> initializeRepository(event.repositoryId)
            is BkxHomeEvent.CheckRepository -> checkRepository(event.repositoryId)
            is BkxHomeEvent.PreviewRepositoryPrune -> pruneRepository(event.repositoryId, dryRun = true)
            is BkxHomeEvent.PruneRepository -> pruneRepository(event.repositoryId, dryRun = false)
            is BkxHomeEvent.SetRepositoryRetention -> setRepositoryRetention(event.repositoryId, event.policy)
            is BkxHomeEvent.PreviewRetentionApply -> applyRetention(event.repositoryId, dryRun = true)
            is BkxHomeEvent.ApplyRetention -> applyRetention(event.repositoryId, dryRun = false)
            is BkxHomeEvent.RemoveRepository -> removeRepository(event.repositoryId)

            is BkxHomeEvent.SelectSnapshotRepository -> selectSnapshotRepository(event.repositoryId)
            BkxHomeEvent.RefreshSnapshots -> refreshSnapshots()
            is BkxHomeEvent.SelectSnapshot -> selectSnapshot(event.snapshot)
            is BkxHomeEvent.BrowseSnapshotPath -> browseSnapshotPath(event.path)
            is BkxHomeEvent.ToggleSnapshotRestorePath -> toggleSnapshotRestorePath(event.path)
            BkxHomeEvent.ClearSnapshotRestorePaths -> _state.update { current -> current.copy(snapshots = current.snapshots.copy(selectedRestorePaths = emptySet(), restorePreview = null, restoreResult = null)) }
            is BkxHomeEvent.SetSnapshotRestoreTarget -> setSnapshotRestoreTarget(event.path)
            is BkxHomeEvent.SetSnapshotOverwriteMode -> _state.update { current -> current.copy(snapshots = current.snapshots.copy(overwriteMode = event.mode, restorePreview = null)) }
            BkxHomeEvent.CompareSnapshotWithPrevious -> compareSnapshotWithPrevious()
            BkxHomeEvent.PreviewSnapshotRestore -> runSnapshotRestore(dryRun = true)
            BkxHomeEvent.ExecuteSnapshotRestore -> runSnapshotRestore(dryRun = false)
            is BkxHomeEvent.ForgetSnapshot -> forgetSnapshot(event.snapshotId)

            is BkxHomeEvent.AddBackupSource -> addBackupSources(listOf(event.source))
            is BkxHomeEvent.RemoveBackupSource -> onEvent(BkxHomeEvent.UpdateBackupDraft(_state.value.backupPlanning.draft.removeSource(event.identity)))
            is BkxHomeEvent.StageStreamingArchive -> stageStreamingArchive(event.archive, forRestore = false)
            BkxHomeEvent.StageStreamingBackupSources -> stageStreamingBackupSources()
            is BkxHomeEvent.UpdateBackupDraft -> {
                nativeChrootPreview = null
                val normalizedDraft = when {
                    event.draft.source?.kind == BackupSourceKind.Chroot && event.draft.engine != BackupEngineKind.Chrootctl ->
                        event.draft.copy(engine = BackupEngineKind.Chrootctl, repositoryId = null)
                    event.draft.source?.kind == BackupSourceKind.Filesystem && event.draft.engine == BackupEngineKind.Chrootctl ->
                        event.draft.copy(engine = BackupEngineKind.Bakery, repositoryId = null)
                    else -> event.draft
                }
                val oldDraft = _state.value.backupPlanning.draft
                val retained = normalizedDraft.sources.mapNotNull { it.providerStream?.ref?.id }.toSet()
                oldDraft.sources.mapNotNull { it.providerStream?.ref?.id }.filterNot { it in retained }.forEach { providerStagingPort?.releaseStreamingDocument(it) }
                val oldOutput = oldDraft.destination?.providerDestination
                val next = if (normalizedDraft.engine != BackupEngineKind.Bakery && normalizedDraft.destination?.providerDestination != null) normalizedDraft.copy(destination = null) else normalizedDraft
                if (oldOutput != null && oldOutput != next.destination?.providerDestination) providerDestinationPort?.discard(oldOutput)
                _state.update { current -> current.copy(backupPlanning = BackupPlanningUiState(draft = next)) }
            }
            BkxHomeEvent.RefreshChrootctlSources -> refreshChrootctlSources()
            is BkxHomeEvent.SelectChrootBackupSource -> selectChrootBackupSource(event.name)
            is BkxHomeEvent.ApplyBackupPlanPreview -> applyIfBound(event.binding, event.preview.requestId, BkxBoundEntityKind.BackupDraft, currentBackupFingerprint(), currentBackupFingerprint()) {
                it.copy(backupPlanning = BackupPlanningUiState.withPreview(it.backupPlanning.draft, event.preview))
            }
            BkxHomeEvent.RequestBackupPlan -> requestBackupPlan()
            BkxHomeEvent.CreateBackup -> createBackup()
            BkxHomeEvent.SaveChrootExportJob -> saveChrootExportJob()
            is BkxHomeEvent.SetChrootImportSource -> invalidateChrootImportPreview { copy(sourceLocation = event.location, preview = null, confirmationArmed = false, error = null) }
            is BkxHomeEvent.SetChrootImportName -> invalidateChrootImportPreview { copy(requestedName = event.name, preview = null, confirmationArmed = false) }
            is BkxHomeEvent.SetChrootImportConflict -> invalidateChrootImportPreview { copy(conflict = event.conflict, preview = null, confirmationArmed = false) }
            is BkxHomeEvent.SetChrootImportStrategy -> invalidateChrootImportPreview { copy(strategy = event.strategy, preview = null, confirmationArmed = false) }
            is BkxHomeEvent.SetChrootImportLegacyAllowed -> invalidateChrootImportPreview { copy(allowLegacyMetadata = event.allowed, preview = null, confirmationArmed = false) }
            BkxHomeEvent.PreviewChrootImport -> previewChrootImport()
            BkxHomeEvent.ArmChrootImportConfirmation -> updateChrootImport { copy(confirmationArmed = true) }
            BkxHomeEvent.ExecuteChrootImport -> executeChrootImport()
            BkxHomeEvent.CleanupChrootImportStaging -> cleanupChrootImportStaging()

            is BkxHomeEvent.SelectArchive -> navigate { current ->
                current.copy(
                    archiveReadOnly = current.archiveReadOnly.copy(selectedArchive = event.archive),
                    archiveDetailSection = ArchiveDetailSection.Overview,
                )
            }
            is BkxHomeEvent.ApplyArchiveList -> _state.update { current ->
                current.copy(archiveReadOnly = current.archiveReadOnly.copy(listState = ArchiveWorkflowUiState.Content(event.archives)))
            }
            is BkxHomeEvent.ApplyArchiveInfo -> applyIfBound(event.binding, event.binding?.requestId ?: "", BkxBoundEntityKind.Archive, currentArchiveId()) { current ->
                current.copy(
                    archiveReadOnly = current.archiveReadOnly.copy(
                        selectedArchive = event.info.archive,
                        infoState = ArchiveWorkflowUiState.Content(event.info),
                    ),
                )
            }
            is BkxHomeEvent.ApplyArchiveBrowsePage -> applyIfBound(event.binding, event.binding?.requestId ?: "", BkxBoundEntityKind.Archive, currentArchiveId()) { current ->
                current.copy(archiveReadOnly = current.archiveReadOnly.copy(browsePage = event.page))
            }
            is BkxHomeEvent.ApplyArchiveVerification -> applyIfBound(event.binding, event.result.requestId, BkxBoundEntityKind.Archive, currentArchiveId()) { current ->
                current.copy(archiveReadOnly = current.archiveReadOnly.copy(verification = event.result.toArchiveVerificationUiState()))
            }
            BkxHomeEvent.RefreshArchives -> refreshArchives()
            is BkxHomeEvent.LoadArchiveDetails -> loadArchiveDetails(event.archive)
            is BkxHomeEvent.BrowseArchive -> {
                navigate { it.copy(selectedDestination = BkxDestination.Archives, archiveDetailSection = ArchiveDetailSection.Contents, archiveReadOnly = it.archiveReadOnly.copy(selectedArchive = event.archive)) }
                browseArchive(event.archive, event.pageToken)
            }
            is BkxHomeEvent.VerifyArchive -> verifyArchive(event.archive)
            is BkxHomeEvent.PrepareRestore -> prepareRestore(event.archive)

            is BkxHomeEvent.UpdateRestoreDraft -> _state.update { current ->
                current.copy(restore = RestoreUiState(draft = event.draft))
            }
            is BkxHomeEvent.ApplyRestorePreview -> applyIfBound(event.binding, event.preview.requestId, BkxBoundEntityKind.RestoreDraft, currentRestoreFingerprint(), currentRestoreFingerprint()) { current ->
                current.copy(restore = current.restore.copy(preview = event.preview, confirmation = null))
            }
            is BkxHomeEvent.ConfirmRestoreExtraction -> _state.update { current ->
                current.copy(restore = current.restore.copy(confirmation = event.confirmation))
            }
            BkxHomeEvent.RequestRestorePreview -> requestRestorePreview()
            BkxHomeEvent.ExecuteRestore -> executeRestore()

            is BkxHomeEvent.UpdateTransferDraft -> _state.update { current ->
                current.copy(transfer = TransferUiState(draft = event.draft))
            }
            is BkxHomeEvent.ApplyTransferPreview -> applyIfBound(event.binding, event.preview.requestId, BkxBoundEntityKind.TransferDraft, currentTransferFingerprint(), currentTransferFingerprint()) { current ->
                current.copy(transfer = current.transfer.copy(preview = event.preview))
            }
            is BkxHomeEvent.ApplyTransferResult -> applyIfBound(event.binding, event.result.requestId, BkxBoundEntityKind.TransferDraft, currentTransferFingerprint(), currentTransferFingerprint()) { current ->
                current.copy(transfer = current.transfer.copy(result = event.result.toTransferResultUiState()))
            }
            BkxHomeEvent.RequestTransferPreview -> requestTransferPreview()
            BkxHomeEvent.RunTransfer -> runTransfer()

            is BkxHomeEvent.OpenFilesystemBrowser -> openFilesystemBrowser(event.target, event.initialPath, event.editorKey)
            is BkxHomeEvent.CompleteFilesystemProviderSelection -> completeFilesystemProviderSelection(event.requestId, event.kind, listOf(event.uri), null)
            is BkxHomeEvent.CompleteFilesystemProviderBatch -> completeFilesystemProviderSelection(event.requestId, event.kind, event.uris, event.flags)
            is BkxHomeEvent.FilesystemPickerError -> {
                if (storageRequestActive(event.requestId)) {
                    invalidateFilesystemListing()
                    _state.update { current -> current.copy(filesystemBrowser = current.filesystemBrowser.copy(
                        error = event.message, loading = false, listedPath = null)) }
                }
            }
            is BkxHomeEvent.ConsumeEditorStorageSelection -> _state.update { current ->
                if (current.editorStorageSelection?.ownerKey == event.ownerKey) current.copy(editorStorageSelection = null) else current
            }
            is BkxHomeEvent.RefreshStorageVolumes -> if (_state.value.filesystemBrowser.requestId == event.requestId) refreshStorageCatalog(mediaChanged = true)
            is BkxHomeEvent.StorageReferenceRecoveryError -> if (storageRequestActive(event.requestId)) {
                _state.update { it.copy(storageLibraryError = "Could not complete permission recovery. Choose the exact saved location using the Android picker.") }
            }
            is BkxHomeEvent.RefreshStorageReferences -> if (storageRequestActive(event.requestId)) {
                if (!_state.value.storageLibraryReady) readStorageLibrary()
                refreshStorageCatalog()
            }
            BkxHomeEvent.LoadMoreFilesystemEntries -> {
                val browser = _state.value.filesystemBrowser
                browser.nextPageRequest()?.let { loadFilesystem(it.path, it.offset) }
            }
            is BkxHomeEvent.LoadFilesystemPage -> {
                val browser = _state.value.filesystemBrowser
                if (!browser.basketVerificationPending && (if (event.page.replay) browser.previousWindowRequest() else browser.nextPageRequest()) == event.page) {
                    loadFilesystem(event.page.path, event.page.offset, replay = event.page.replay)
                }
            }
            is BkxHomeEvent.SetFilesystemProjection -> {
                val browser = _state.value.filesystemBrowser
                if (browser.open && (browser.listingCurrent || browser.projectionLoading || browser.projectionPaused || browser.error != null) && browser.requestId == event.requestId &&
                    browser.currentPath == event.path && browser.showHidden == event.showHidden &&
                    event.projection != browser.listingProjection && event.projection.toByteArray(Charsets.UTF_8).size <= 4096 &&
                    !browser.basketVerificationPending && !browser.volumeVerificationPending) {
                    if (browser.listingVersion == 2) {
                        val criteria = event.criteria?.takeIf { it.wire() == event.projection }
                        if (event.criteria == null || criteria != null || event.projection.isEmpty())
                            loadFilesystem(event.path, projection = event.projection, requestedCriteria = criteria)
                    }
                    else if (event.projection.isEmpty()) loadFilesystem(event.path)
                    else event.criteria?.takeIf { it.wire() == event.projection }?.let { loadFilesystem(event.path, legacyCriteria = it, legacyWire = event.projection) }
                }
            }
            is BkxHomeEvent.PauseFilesystemProjection -> {
                val browser = _state.value.filesystemBrowser
                val paused = FilesystemPaginationPolicy.pauseProjection(browser, event.requestId, event.snapshotId, browser.listingRevision)
                if (paused != null) {
                    val revision = invalidateFilesystemListing()
                    _state.update { it.copy(filesystemBrowser = paused.copy(listingRevision = revision)) }
                }
            }
            is BkxHomeEvent.ResumeFilesystemProjection -> {
                val browser = _state.value.filesystemBrowser
                if (browser.open && browser.projectionPaused && browser.requestId == event.requestId && browser.listingSnapshotId == event.snapshotId &&
                    !browser.volumeVerificationPending && !browser.basketVerificationPending && !browser.catalogRefreshing) {
                    if (browser.localProjectionCriteria != null) loadFilesystem(browser.currentPath,
                        legacyCriteria = browser.localProjectionCriteria, legacyWire = browser.listingProjection)
                    else loadFilesystem(browser.currentPath, projection = browser.listingProjection, requestedCriteria = browser.requestedProjectionCriteria)
                }
            }
            is BkxHomeEvent.PauseFilesystemPage -> {
                val current = _state.value.filesystemBrowser
                val restored = FilesystemPaginationPolicy.pauseContinuation(current, event.page, current.listingRevision)
                if (restored != null) {
                    val revision = invalidateFilesystemListing(preserveLegacy = restored.localProjectionComplete)
                    _state.update { it.copy(filesystemBrowser = restored.copy(listingRevision = revision)) }
                }
            }
            is BkxHomeEvent.NavigateFilesystem -> loadFilesystem(event.path)
            is BkxHomeEvent.NavigateFilesystemHistory -> openStorageLocation(event.request.requestId, event.request.ref, event.request)
            is BkxHomeEvent.CreateFilesystemFolder -> createFilesystemFolder(event.name)
            BkxHomeEvent.ToggleFilesystemHidden -> {
                val browser = _state.value.filesystemBrowser
                if (browser.open && browser.currentPath.isNotBlank() && !browser.volumeVerificationPending &&
                    !(browser.catalogRefreshing && RemovableVolumePolicy.isObservedVolumePath(browser.currentPath))) {
                    filesystemShowHiddenPreference = !browser.showHidden
                    pickerPreferenceStore?.setShowHidden(filesystemShowHiddenPreference)
                    // Invalidate the old listing before requesting a differently filtered page.
                    invalidateFilesystemListing()
                    _state.update { current -> current.copy(filesystemBrowser = current.filesystemBrowser.copy(
                        showHidden = filesystemShowHiddenPreference, listedPath = null, nextOffset = null, entries = emptyList())) }
                    loadFilesystem(browser.currentPath)
                }
            }
            is BkxHomeEvent.SelectNativeBackupBatch -> selectNativeBackupBatch(event.batch)
            is BkxHomeEvent.SelectFilesystemPath -> selectFilesystemPath(event.path, event.isDirectory)
            is BkxHomeEvent.OpenStorageLocation -> openStorageLocation(event.requestId, event.ref)
            is BkxHomeEvent.PinStorageLocation -> pinStorageLocation(event.requestId, event.providerUri, event.replace, event.expectedRef)
            is BkxHomeEvent.ReauthorizeStorageLocation -> reauthorizeStorageLocation(event)
            is BkxHomeEvent.RemoveStorageFavorite -> if (storageRequestActive(event.requestId)) {
                storageLibraryEditSequence.incrementAndGet()
                changeStorageLibrary { it.unpin(event.ref) }
            }
            is BkxHomeEvent.ForgetStorageVisit -> if (storageRequestActive(event.requestId)) {
                storageLibraryEditSequence.incrementAndGet()
                changeStorageLibrary { it.forget(event.ref) }
            }
            is BkxHomeEvent.ClearStorageVisits -> if (storageRequestActive(event.requestId)) {
                storageLibraryEditSequence.incrementAndGet()
                changeStorageLibrary { it.clearRecent() }
            }
            BkxHomeEvent.CloseFilesystemBrowser -> {
                pickerPreferenceStore?.clearInterrupted(_state.value.filesystemBrowser.requestId)
                filesystemPickerSequence.incrementAndGet()
                invalidateFilesystemListing()
                _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
            }
            is BkxHomeEvent.ImportProviderBackupTree -> importProviderBackupTree(event.uri)
            is BkxHomeEvent.ImportProviderArchive -> importProviderArchive(event.uri)
            is BkxHomeEvent.ImportProviderTransferTree -> importProviderTransferTree(event.uri)

            BkxHomeEvent.ConnectGoogleDrive -> refreshGoogleDriveAuthorization(allowConsent = true)
            BkxHomeEvent.RefreshGoogleDrive -> refreshGoogleDriveAuthorization(allowConsent = false)
            BkxHomeEvent.GoogleDriveConsentLaunched -> _state.update { current ->
                current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Connecting, pendingConsent = null, message = "Waiting for Google Drive authorization…"))
            }
            is BkxHomeEvent.CompleteGoogleDriveAuthorization -> completeGoogleDriveAuthorization(event.data)
            BkxHomeEvent.DisconnectGoogleDrive -> disconnectGoogleDrive()

            is BkxHomeEvent.UpdateSettings -> updateSettings(event.settings)
            is BkxHomeEvent.ConsumeUiMessage -> _state.update { current ->
                if (current.uiMessage?.id == event.id) current.copy(uiMessage = null) else current
            }

            is BkxHomeEvent.TrackOperationStarted -> updateOperationRuntime { runtime ->
                operationProgressTracker.trackStarted(
                    state = runtime,
                    requestId = event.requestId,
                    operation = event.operation,
                    startedAtEpochMillis = event.startedAtEpochMillis,
                    cancelFilePath = event.cancelFilePath,
                )
            }
            is BkxHomeEvent.ConsumeOperationProgress -> updateOperationRuntime { runtime ->
                operationProgressTracker.consume(runtime, event.progress, event.observedAtEpochMillis)
            }
            is BkxHomeEvent.ApplyOperationFailure -> {
                updateOperationRuntime { runtime ->
                    operationProgressTracker.fail(runtime, event.requestId, event.failure, event.failedAtEpochMillis)
                }
                _state.update { current -> current.copy(operationResult = OperationResultUiState.Failed(event.failure)) }
            }
            is BkxHomeEvent.RequestOperationCancellation -> updateOperationRuntime { runtime ->
                operationProgressTracker.markCancelling(runtime, event.requestId, event.cancelRequestId, event.requestedAtEpochMillis)
            }
            is BkxHomeEvent.SubmitOperationCancellation -> submitOperationCancellation(event)
            is BkxHomeEvent.ReconnectOperations -> updateOperationRuntime {
                operationProgressTracker.reconnect(event.snapshot)
            }
            is BkxHomeEvent.FocusActiveOperation -> updateOperationRuntimeAndSelectActivity { runtime ->
                operationProgressTracker.focus(runtime, event.requestId)
            }
            is BkxHomeEvent.OpenDeepLink -> openDeepLink(event.uri)
        }
    }


    private fun navigate(transform: (BkxHomeUiState) -> BkxHomeUiState) {
        pickerPreferenceStore?.clearInterrupted(_state.value.filesystemBrowser.requestId)
        val generation = routeSequence.incrementAndGet()
        filesystemPickerSequence.incrementAndGet()
        invalidateFilesystemListing()
        _state.update { current -> transform(current).copy(routeGeneration = generation, filesystemBrowser = FilesystemBrowserUiState(), editorStorageSelection = null) }
    }

    private fun openDeepLink(uri: String) {
        val target = BkxDeepLinkCodec.parse(uri) ?: run {
            _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), "BKX link is not recognized.")) }
            return
        }
        navigate { current ->
            current.copy(
                selectedDestination = target.destination,
                backupRoute = target.backupRoute ?: if (target.destination == BkxDestination.Backup) current.backupRoute else current.backupRoute,
                moreRoute = target.moreRoute ?: if (target.destination == BkxDestination.More) current.moreRoute else MoreRoute.Overview,
                archiveDetailSection = target.archiveSection ?: current.archiveDetailSection,
            )
        }
        hydrateDestination(target.destination)
        target.entityId?.let { entityId ->
            if (target.destination == BkxDestination.Activity) {
                onEvent(BkxHomeEvent.FocusActiveOperation(entityId))
            }
        }
    }

    private fun bindResponse(
        request: BridgeRequestEnvelope,
        kind: BkxBoundEntityKind,
        entityId: String,
        draftFingerprint: String? = null,
    ): BkxResponseBinding {
        val current = _state.value
        val binding = BkxResponseBinding(
            requestId = request.requestId,
            routeKey = current.currentRouteKey,
            routeGeneration = current.routeGeneration,
            entityKind = kind,
            entityId = entityId,
            draftFingerprint = draftFingerprint,
        )
        activeResponseBindings[request.requestId] = binding
        return binding
    }

    private fun applyIfBound(
        binding: BkxResponseBinding?,
        resultRequestId: String,
        kind: BkxBoundEntityKind,
        currentEntityId: String?,
        currentDraftFingerprint: String? = null,
        transform: (BkxHomeUiState) -> BkxHomeUiState,
    ) {
        if (binding == null) {
            _state.update(transform)
            return
        }
        if (binding.entityKind != kind) return
        if (!binding.accepts(resultRequestId, _state.value.currentRouteKey, _state.value.routeGeneration, currentEntityId, currentDraftFingerprint)) return
        activeResponseBindings.remove(binding.requestId)
        _state.update(transform)
    }

    private fun acceptActiveBinding(
        resultRequestId: String,
        kind: BkxBoundEntityKind,
        boundEntityId: String,
        currentEntityId: String?,
        currentDraftFingerprint: String? = null,
    ): Boolean {
        val binding = activeResponseBindings[resultRequestId] ?: return true
        if (binding.entityKind != kind || binding.entityId != boundEntityId) return false
        val accepted = binding.accepts(
            resultRequestId = resultRequestId,
            currentRouteKey = _state.value.currentRouteKey,
            currentRouteGeneration = _state.value.routeGeneration,
            currentEntityId = currentEntityId,
            currentDraftFingerprint = currentDraftFingerprint,
        )
        if (accepted) activeResponseBindings.remove(resultRequestId)
        return accepted
    }

    private fun currentArchiveId(): String? = _state.value.archiveReadOnly.selectedArchive?.archiveId

    private fun currentBackupFingerprint(): String = _state.value.backupPlanning.draft.fingerprint()

    private fun currentRestoreFingerprint(): String = _state.value.restore.draft.fingerprint()

    private fun currentTransferFingerprint(): String = _state.value.transfer.draft.fingerprint()

    private fun filesystemEntityId(path: String, showHidden: Boolean): String = "${_state.value.filesystemBrowser.requestId}|$path|hidden=$showHidden"

    private fun currentFilesystemEntityId(): String? {
        val browser = _state.value.filesystemBrowser
        if (!browser.open || browser.currentPath.isBlank()) return null
        return filesystemEntityId(browser.currentPath, browser.showHidden)
    }

    private fun currentSnapshotBrowseEntityId(): String? {
        val snapshots = _state.value.snapshots
        val repo = snapshots.repositoryId ?: return null
        val snapshot = snapshots.selectedSnapshot?.id ?: return null
        return "$repo:$snapshot:${snapshots.browsePath}"
    }

    private fun currentSnapshotDiffEntityId(): String? {
        val snapshots = _state.value.snapshots
        val repo = snapshots.repositoryId ?: return null
        val snapshot = snapshots.selectedSnapshot?.id ?: return null
        val previous = snapshots.compareTargetId ?: return null
        return "$repo:$snapshot:$previous"
    }

    private fun currentSnapshotRestoreEntityId(dryRun: Boolean): String? {
        val snapshots = _state.value.snapshots
        val repo = snapshots.repositoryId ?: return null
        val snapshot = snapshots.selectedSnapshot?.id ?: return null
        return "$repo:$snapshot:${snapshots.restoreTarget.trim()}:${snapshots.restoreIncludes.joinToString("|")}:$dryRun"
    }

    private fun clearBackupPreviewIfCurrent(draftFingerprint: String, message: String) {
        _state.update { current ->
            if (current.backupPlanning.draft.fingerprint() == draftFingerprint) {
                current.copy(
                    backupPlanning = BackupPlanningUiState(draft = current.backupPlanning.draft),
                    uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), message),
                )
            } else {
                current
            }
        }
    }

    // A late failure must not clear a newer review of the same draft.
    private fun finishBackupReviewFailure(requestId: String, message: String) {
        _state.update { current ->
            if (current.backupPlanning.planRequestId != requestId || current.backupPlanning.preview != null) current
            else current.copy(
                backupPlanning = BackupPlanningUiState(draft = current.backupPlanning.draft),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), message),
            )
        }
    }

    private fun requestBackupPlan() {
        if (!_state.value.actionGate(BkxProductAction.ReviewBackup).allowed) return
        val draft = _state.value.backupPlanning.draft
        if (draft.validationIssues().isNotEmpty() || !providerSourcesReady(draft) || !providerDestinationReady(draft)) return
        val draftFingerprint = draft.fingerprint()
        if (draft.engine == BackupEngineKind.Chrootctl) {
            requestChrootBackupPlan(draft, draftFingerprint)
            return
        }
        val request = if (draft.engine == com.mikeyphw.bkx.android.core.backup.BackupEngineKind.Restic) {
            val repository = _state.value.repositories.items.firstOrNull { it.repositoryId == draft.repositoryId }
                ?: return
            RepositoryRequestBuilder.snapshot(
                requestId = nextRequestId("backup-plan"), repository = repository,
                sources = draft.filesystemSources, excludes = draft.filters.excludePatterns,
                verify = draft.verification.verifyAfterCreate, dryRun = true,
            )
        } else backupRequestBuilder.buildPlanRequest(nextRequestId("backup-plan"), draft)
        bindResponse(request, BkxBoundEntityKind.BackupDraft, draftFingerprint, draftFingerprint)
        _state.update { current -> current.copy(backupPlanning = current.backupPlanning.copy(planRequestId = request.requestId, preview = null)) }
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { failure -> finishBackupReviewFailure(request.requestId, failure.message) },
            beforeDispatch = {
                val current = _state.value.backupPlanning
                val valid = current.planRequestId == request.requestId && current.draft.fingerprint() == draftFingerprint &&
                    providerSourcesReady(draft) && providerDestinationReady(draft)
                if (!valid) finishBackupReviewFailure(request.requestId, "Backup review expired. Review the current selections again.")
                valid
            },
        ) { result ->
            if (_state.value.backupPlanning.planRequestId != request.requestId) return@executeRequest
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.BackupDraft, draftFingerprint, _state.value.backupPlanning.draft.fingerprint(), currentBackupFingerprint())) {
                finishBackupReviewFailure(request.requestId, "Backup review no longer matches the current screen. Review again.")
                return@executeRequest
            }
            if (result.status == BridgeResultStatus.Success) {
                val token = result.artifacts.firstOrNull { it.label == "backup_plan" }?.sha256 ?: result.requestId
                val preview = BackupPlanPreview(
                    requestId = result.requestId,
                    planToken = token,
                    draftFingerprint = draftFingerprint,
                    filesTotal = result.metrics?.filesTotal,
                    bytesTotal = result.metrics?.bytesTotal,
                    warnings = result.errors.map {
                        BackupPlanWarning(it.code, it.message, BackupWarningSeverity.Warning)
                    },
                    verificationExpectations = if (draft.destination?.providerDestination != null) {
                        listOf(BackupVerificationExpectation("saf_sha256", "Reopen every published provider document and verify its exact bytes before reporting success."))
                    } else if (draft.verification.verifyAfterCreate) {
                        listOf(BackupVerificationExpectation("sha256", "Verify the completed archive before reporting success."))
                    } else {
                        emptyList()
                    },
                )
                _state.update { current -> current.copy(backupPlanning = BackupPlanningUiState.withPreview(current.backupPlanning.draft, preview)) }
            }
        }
    }

    private fun saveChrootExportJob() {
        val draft = _state.value.backupPlanning.draft
        val plan = runCatching { ChrootBackupDomain.exportPlan(draft) }.getOrElse {
            _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), it.message ?: "Select a chroot and destination before saving the job.")) }
            return
        }
        val safeName = plan.chrootName.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifBlank { "chroot" }
        createSavedJob(SavedJobDraft(
            jobId = "chroot-export-$safeName-${System.currentTimeMillis().toString(36)}",
            name = "Export ${plan.chrootName}",
            description = "Native chrootctl export published by BKX",
            tags = listOf("chrootctl", "export"),
            operation = ChrootctlSavedJobContract.exportSpec(plan),
        ))
    }

    private fun createBackup() {
        if (!_state.value.actionGate(BkxProductAction.StartBackup).allowed) return
        val planning = _state.value.backupPlanning
        if (!planning.canCreateBackup) return
        val draft = planning.draft
        if (!providerSourcesReady(draft) || !providerDestinationReady(draft)) return
        if (draft.engine == BackupEngineKind.Chrootctl) {
            createChrootBackup(draft)
            return
        }
        val request = if (draft.engine == com.mikeyphw.bkx.android.core.backup.BackupEngineKind.Restic) {
            val repository = _state.value.repositories.items.firstOrNull { it.repositoryId == draft.repositoryId }
                ?: return
            RepositoryRequestBuilder.snapshot(
                requestId = nextRequestId("backup-snapshot"), repository = repository,
                sources = draft.filesystemSources, excludes = draft.filters.excludePatterns,
                verify = draft.verification.verifyAfterCreate,
            )
        } else backupRequestBuilder.buildCreateRequest(nextRequestId("backup-create"), draft, planning.preview)
        val output = draft.destination?.providerDestination
        executeRequest(request, recordInHistory = true, feedbackDestination = BkxDestination.Backup,
            publication = output,
            onFailure = { failure -> if (output != null || draft.sources.any { it.providerStream != null }) clearBackupPreviewIfCurrent(draft.fingerprint(), failure.message) },
            beforeDispatch = { currentBackupFingerprint() == draft.fingerprint() && providerSourcesReady(draft) && providerDestinationReady(draft) }) { result ->
            if (result.status == BridgeResultStatus.Success) {
                if (draft.engine == com.mikeyphw.bkx.android.core.backup.BackupEngineKind.Restic) {
                    draft.repositoryId?.let { selectSnapshotRepository(it) }
                    refreshSnapshots()
                } else {
                    if (output != null && currentBackupFingerprint() == draft.fingerprint()) {
                        onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(destination = null)))
                    }
                    refreshArchives()
                }
            }
        }
    }

    private fun refreshChrootctlSources() {
        val readinessPort = chrootctlReadinessPort
        val bridge = chrootctlBridgePort
        if (readinessPort == null || bridge == null) {
            _state.update { it.copy(chrootctlMessage = "chrootctl integration is unavailable in this build.") }
            return
        }
        _state.update { it.copy(chrootctlLoading = true, chrootctlMessage = null) }
        viewModelScope.launch {
            runCatching {
                val readiness = readinessPort.probe()
                val inventory = if (readiness.ready) bridge.listChroots(nextRequestId("chroots-list")) else emptyList()
                readiness to inventory
            }.onSuccess { (readiness, inventory) ->
                _state.update { it.copy(chrootctlReadiness = readiness, chrootctlInventory = inventory, chrootctlLoading = false, chrootctlMessage = if (readiness.ready) null else readiness.detail) }
            }.onFailure { error ->
                _state.update { it.copy(chrootctlLoading = false, chrootctlMessage = error.message ?: "Could not query chrootctl.") }
            }
        }
    }

    private fun selectChrootBackupSource(name: String) {
        val record = _state.value.chrootctlInventory.firstOrNull { it.name == name && it.installed } ?: return
        nativeChrootPreview = null
        val source = ChrootBackupDomain.source(record)
        onEvent(BkxHomeEvent.UpdateBackupDraft(_state.value.backupPlanning.draft.copy(source = source, additionalSources = emptyList(), engine = BackupEngineKind.Chrootctl, repositoryId = null)))
    }

    private fun requestChrootBackupPlan(draft: BackupPlanDraft, draftFingerprint: String) {
        val coordinator = chrootctlExportCoordinator ?: return
        val requestId = nextRequestId("chrootctl-preview")
        _state.update { current -> current.copy(backupPlanning = current.backupPlanning.copy(planRequestId = requestId, preview = null)) }
        viewModelScope.launch {
            runCatching { coordinator.preview(ChrootBackupDomain.exportPlan(draft)) }
                .onSuccess { native ->
                    if (_state.value.backupPlanning.planRequestId != requestId || _state.value.backupPlanning.draft.fingerprint() != draftFingerprint) return@onSuccess
                    nativeChrootPreview = native
                    _state.update { current -> current.copy(backupPlanning = BackupPlanningUiState.withPreview(current.backupPlanning.draft, ChrootBackupDomain.preview(draft, native))) }
                }
                .onFailure { error ->
                    finishBackupReviewFailure(requestId, error.message ?: "Could not preview the chroot export.")
                }
        }
    }

    private fun createChrootBackup(draft: BackupPlanDraft) {
        val coordinator = chrootctlExportCoordinator ?: return
        val preview = nativeChrootPreview ?: return
        val plan = ChrootBackupDomain.exportPlan(draft)
        if (preview.planFingerprint != plan.fingerprint()) return
        viewModelScope.launch {
            _state.update { it.copy(chrootctlMessage = "Starting native chrootctl export…") }
            runCatching {
                coordinator.exportAndPublish(plan, preview) { progress ->
                    _state.update { it.copy(chrootctlMessage = progress.message) }
                }
            }.onSuccess { publication ->
                nativeChrootPreview = null
                _state.update { it.copy(chrootctlMessage = "Chroot ${publication.chrootName} published and verified.") }
                refreshArchives()
            }.onFailure { error ->
                _state.update { it.copy(chrootctlMessage = error.message ?: "Chroot export failed.") }
            }
        }
    }

    private fun refreshArchives() {
        val roots = buildList {
            addAll(archiveRootsProvider(_state.value.rootAvailable))
            if (_state.value.googleDrive.connected) add(GoogleDriveRcloneConfig.rootUri)
        }
        val request = archiveRequestBuilder.buildListRequest(nextRequestId("archives-list"), roots = roots)
        bindResponse(request, BkxBoundEntityKind.Archive, "archive-list:${roots.joinToString("|")}")
        _state.update { current ->
            current.copy(
                archiveReadOnly = current.archiveReadOnly.copy(listState = ArchiveWorkflowUiState.Loading),
            )
        }
        executeRequest(request, recordInHistory = false, deliverFailureResults = true) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Archive, "archive-list:${roots.joinToString("|")}", "archive-list:${roots.joinToString("|")}")) return@executeRequest
            if (result.status == BridgeResultStatus.Success) {
                val archives = result.artifacts
                    .filter { it.label == "archive" && (it.path.startsWith("/") || it.path.startsWith("rclone://", ignoreCase = true)) }
                    .distinctBy { it.path }
                    .map { artifact ->
                        ArchiveListItem(
                            archive = archiveLocation(artifact.path),
                            sizeBytes = artifact.sizeBytes,
                            createdAtEpochMillis = artifact.modifiedAtEpochMillis,
                            verification = com.mikeyphw.bkx.android.core.archives.ArchiveVerificationUiState.NotStarted,
                        )
                    }
                _state.update { current ->
                    val currentSelected = current.archiveReadOnly.selectedArchive
                    val selectedStillPresent = currentSelected == null || currentSelected.providerStream != null || archives.any { it.archive.archiveId == currentSelected.archiveId && it.archive.stagedPath == currentSelected.stagedPath }
                    current.copy(
                        archiveReadOnly = current.archiveReadOnly.copy(
                            listState = ArchiveWorkflowUiState.Content(archives),
                            selectedArchive = currentSelected.takeIf { selectedStillPresent },
                            infoState = if (selectedStillPresent) current.archiveReadOnly.infoState else ArchiveWorkflowUiState.Idle,
                            browsePage = current.archiveReadOnly.browsePage.takeIf { selectedStillPresent },
                            verification = if (selectedStillPresent) current.archiveReadOnly.verification else com.mikeyphw.bkx.android.core.archives.ArchiveVerificationUiState.NotStarted,
                        ),
                    )
                }
            } else {
                _state.update { current ->
                    current.copy(
                        archiveReadOnly = current.archiveReadOnly.copy(
                            listState = ArchiveWorkflowUiState.Failed(result.errors, result.summary),
                        ),
                    )
                }
            }
        }
    }

    private fun loadArchiveDetails(archive: ArchiveLocation) {
        _state.value.archiveReadOnly.selectedArchive?.providerStream?.ref?.id?.takeIf { it != archive.providerStream?.ref?.id }?.let { providerStagingPort?.releaseStreamingDocument(it) }
        navigate { current ->
            current.copy(
                selectedDestination = BkxDestination.Archives,
                archiveReadOnly = current.archiveReadOnly.copy(
                    selectedArchive = archive,
                    infoState = ArchiveWorkflowUiState.Loading,
                    browsePage = null,
                ),
                archiveDetailSection = ArchiveDetailSection.Overview,
            )
        }
        val request = archiveRequestBuilder.buildInfoRequest(nextRequestId("archive-info"), archive)
        bindResponse(request, BkxBoundEntityKind.Archive, archive.archiveId)
        executeRequest(request, recordInHistory = false, deliverFailureResults = true) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Archive, archive.archiveId, currentArchiveId())) return@executeRequest
            if (result.status == BridgeResultStatus.Success) {
                val match = Regex("Archive: (\\d+) entries, (\\d+) uncompressed bytes, format ([^.]+)").find(result.summary)
                val info = ArchiveInfoSummary(
                    archive = archive,
                    entryCount = match?.groupValues?.getOrNull(1)?.toLongOrNull(),
                    uncompressedSizeBytes = match?.groupValues?.getOrNull(2)?.toLongOrNull(),
                    formatVersion = match?.groupValues?.getOrNull(3)?.trim(),
                    warnings = result.errors.map { it.message },
                )
                _state.update { current ->
                    current.copy(archiveReadOnly = current.archiveReadOnly.copy(infoState = ArchiveWorkflowUiState.Content(info)))
                }
            } else {
                _state.update { current ->
                    current.copy(archiveReadOnly = current.archiveReadOnly.copy(infoState = ArchiveWorkflowUiState.Failed(result.errors, result.summary)))
                }
            }
        }
    }

    private fun browseArchive(archive: ArchiveLocation, pageToken: String?) {
        val requestPage = ArchiveBrowsePageRequest(archive = archive, pageToken = pageToken)
        val request = archiveRequestBuilder.buildBrowseRequest(nextRequestId("archive-browse"), requestPage)
        bindResponse(request, BkxBoundEntityKind.Archive, archive.archiveId)
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current -> current.copy(archiveReadOnly = current.archiveReadOnly.copy(browsePage = null, infoState = ArchiveWorkflowUiState.Failed(emptyList(), failure.message))) }
            },
        ) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Archive, archive.archiveId, currentArchiveId())) return@executeRequest
            val entries = result.artifacts.mapNotNull { artifact ->
                when (artifact.label) {
                    "archive_entry" -> ArchiveEntrySummary(artifact.path, ArchiveEntryType.File, sizeBytes = artifact.sizeBytes)
                    "archive_entry_dir" -> ArchiveEntrySummary(artifact.path.trimEnd('/'), ArchiveEntryType.Directory, sizeBytes = artifact.sizeBytes)
                    "archive_entry_symlink" -> ArchiveEntrySummary(artifact.path, ArchiveEntryType.Symlink, sizeBytes = artifact.sizeBytes)
                    "archive_entry_special" -> ArchiveEntrySummary(artifact.path, ArchiveEntryType.Special, sizeBytes = artifact.sizeBytes)
                    else -> null
                }
            }
            val next = result.artifacts.firstOrNull { it.label == "archive_next_page" }?.path?.substringAfterLast('/')
            val total = Regex("of (\\d+) matching entries").find(result.summary)?.groupValues?.getOrNull(1)?.toLongOrNull()
            _state.update { current ->
                current.copy(
                    archiveReadOnly = current.archiveReadOnly.copy(
                        selectedArchive = archive,
                        browsePage = ArchiveBrowsePage(requestPage, entries, nextPageToken = next, totalEntriesEstimate = total),
                    ),
                )
            }
        }
    }

    private fun verifyArchive(archive: ArchiveLocation) {
        navigate { current -> current.copy(selectedDestination = BkxDestination.Archives, archiveReadOnly = current.archiveReadOnly.copy(selectedArchive = archive)) }
        val request = archiveRequestBuilder.buildVerifyRequest(nextRequestId("archive-verify"), archive)
        bindResponse(request, BkxBoundEntityKind.Archive, archive.archiveId)
        executeRequest(request, recordInHistory = true, feedbackDestination = BkxDestination.Archives, deliverFailureResults = true) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Archive, archive.archiveId, currentArchiveId())) return@executeRequest
            _state.update { current ->
                current.copy(
                    archiveReadOnly = current.archiveReadOnly.copy(
                        selectedArchive = archive,
                        verification = result.toArchiveVerificationUiState(),
                    ),
                )
            }
        }
    }

    private fun stageStreamingArchive(archive: ArchiveLocation, forRestore: Boolean) {
        val stream = archive.providerStream ?: return
        if (currentArchiveId() != archive.archiveId) return
        stageProvider("archive", { currentArchiveId().orEmpty() }) { isCurrent ->
            val port = requireNotNull(providerStagingPort)
            check(port.lookupStreamingDocument(stream.ref.id) == stream) { "Provider permission expired. Pick the archive again." }
            val staged = port.stageDocument(stream.uri)
            if (!isCurrent()) { withContext(Dispatchers.IO) { check(port.releaseStagingLease(staged.leaseId)) }; return@stageProvider }
            port.releaseStreamingDocument(stream.ref.id)
            _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Archive staged for local access.", archiveReadOnly = it.archiveReadOnly.copy(infoState = ArchiveWorkflowUiState.Idle, browsePage = null, verification = com.mikeyphw.bkx.android.core.archives.ArchiveVerificationUiState.NotStarted)) }
            val local = archiveLocation(staged.stagedPath)
            if (forRestore) prepareRestore(local) else loadArchiveDetails(local)
        }
    }

    private fun prepareRestore(archive: ArchiveLocation) {
        if (archive.providerStream != null) {
            stageStreamingArchive(archive, forRestore = true)
            return
        }
        val current = _state.value.restore.draft
        navigate { state ->
            state.copy(
                selectedDestination = BkxDestination.Archives,
                archiveReadOnly = state.archiveReadOnly.copy(selectedArchive = archive),
                archiveDetailSection = ArchiveDetailSection.Restore,
                restore = RestoreUiState(draft = current.copy(archive = archive)),
            )
        }
    }

    private fun requestRestorePreview() {
        val draft = _state.value.restore.draft
        if (draft.validationIssues().isNotEmpty()) return
        val draftFingerprint = draft.fingerprint()
        val request = restoreRequestBuilder.buildPreviewRequest(nextRequestId("restore-preview"), draft)
        bindResponse(request, BkxBoundEntityKind.RestoreDraft, draftFingerprint, draftFingerprint)
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current ->
                    if (current.restore.draft.fingerprint() == draftFingerprint) current.copy(restore = current.restore.copy(message = failure.message, preview = null, confirmation = null)) else current
                }
            },
        ) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.RestoreDraft, draftFingerprint, _state.value.restore.draft.fingerprint())) return@executeRequest
            _state.update { current -> current.copy(restore = current.restore.copy(preview = result.toRestorePreviewSummary(current.restore.draft), confirmation = null)) }
        }
    }

    private fun executeRestore() {
        val restore = _state.value.restore
        if (!restore.canExtract) return
        val request = restoreRequestBuilder.buildExtractRequest(
            nextRequestId("restore-extract"),
            restore.draft,
            restore.preview,
            restore.confirmation,
        )
        executeRequest(request, recordInHistory = true, feedbackDestination = BkxDestination.Archives)
    }

    private fun requestTransferPreview() {
        val draft = _state.value.transfer.draft
        if (draft.validationIssues().isNotEmpty()) return
        val draftFingerprint = draft.fingerprint()
        val request = transferRequestBuilder.buildPreviewRequest(nextRequestId("transfer-plan"), draft)
        bindResponse(request, BkxBoundEntityKind.TransferDraft, draftFingerprint, draftFingerprint)
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current ->
                    if (current.transfer.draft.fingerprint() == draftFingerprint) current.copy(transfer = current.transfer.copy(message = failure.message, preview = null)) else current
                }
            },
        ) { result ->
            if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.TransferDraft, draftFingerprint, _state.value.transfer.draft.fingerprint())) return@executeRequest
            val preview = result.toTransferPreviewSummary(_state.value.transfer.draft)
            _state.update { current -> current.copy(transfer = current.transfer.copy(preview = preview)) }
        }
    }

    private fun runTransfer() {
        val transfer = _state.value.transfer
        if (!transfer.canRun) return
        val request = transferRequestBuilder.buildRunRequest(nextRequestId("transfer-run"), transfer.draft, transfer.preview)
        executeRequest(request, recordInHistory = true, feedbackDestination = BkxDestination.More, deliverFailureResults = true) { result ->
            _state.update { current -> current.copy(transfer = current.transfer.copy(result = result.toTransferResultUiState())) }
        }
    }

    private fun executeRequest(
        request: BridgeRequestEnvelope,
        recordInHistory: Boolean,
        feedbackDestination: BkxDestination? = null,
        deliverFailureResults: Boolean = false,
        onFailure: (OperationFailureUiState) -> Unit = {},
        beforeDispatch: () -> Boolean = { true },
        publication: ProviderDestinationSelection? = null,
        onResult: (BridgeResultEnvelope) -> Unit = {},
    ) {
        fun dispatch() {
            if (beforeDispatch()) executePreparedRequest(request, recordInHistory, feedbackDestination, deliverFailureResults, onFailure, publication, beforeDispatch, onResult)
        }
        if (requestUsesManagedGoogleDrive(request) && googleDriveAuthorizationManager != null) {
            val listing = request.operation == "filesystem.list"
            val cancelAuthorization = authorizeGoogleDriveForOperation(beforeDispatch, showConnecting = !listing) { authorized ->
                if (!beforeDispatch()) return@authorizeGoogleDriveForOperation
                if (authorized) {
                    dispatch()
                } else {
                    onFailure(
                        OperationFailureUiState(
                            kind = OperationFailureKind.PermissionDenied,
                            code = "google_drive_authorization_required",
                            title = "Google Drive authorization required",
                            message = "Reconnect Google Drive before running this operation.",
                        ),
                    )
                }
            }
            if (listing) {
                if (beforeDispatch()) filesystemAuthorizationCancel = cancelAuthorization else cancelAuthorization()
            }
            return
        }
        dispatch()
    }

    private fun executePreparedRequest(
        request: BridgeRequestEnvelope,
        recordInHistory: Boolean,
        feedbackDestination: BkxDestination? = null,
        deliverFailureResults: Boolean = false,
        onFailure: (OperationFailureUiState) -> Unit = {},
        publication: ProviderDestinationSelection? = null,
        beforeDispatch: () -> Boolean = { true },
        onResult: (BridgeResultEnvelope) -> Unit = {},
    ) {
        val startedAt = System.currentTimeMillis()
        if (feedbackDestination != null) {
            _state.update { current ->
                current.copy(
                    operationFeedbackByRequest = current.operationFeedbackByRequest + (
                        OperationFeedbackKey(feedbackDestination, request.requestId) to OperationSurfaceFeedback(
                            requestId = request.requestId,
                            operation = request.operation,
                            startedAtEpochMillis = startedAt,
                        )
                    ),
                    operationFeedback = current.operationFeedback + (
                        feedbackDestination to OperationSurfaceFeedback(
                            requestId = request.requestId,
                            operation = request.operation,
                            startedAtEpochMillis = startedAt,
                        )
                    ),
                    uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), "${operationLabelForMessage(request.operation)} started"),
                )
            }
        }
        viewModelScope.launch {
            if (request.operation == "filesystem.list" && !beforeDispatch()) return@launch
            when (val outcome = operationCoordinator.execute(request, recordInHistory, publication = publication,
                listingSuperseded = { !beforeDispatch() })) {
                is OperationOutcome.Completed -> {
                    val result = outcome.result
                    val uiResult = result.toOperationResultUiState()
                    if (feedbackDestination != null) {
                        updateOperationFeedback(feedbackDestination, request, startedAt, uiResult)
                    }
                    if (result.status == BridgeResultStatus.Success || deliverFailureResults) {
                        onResult(result)
                    } else {
                        onFailure(OperationFailureMapper.fromFinalResult(result))
                    }
                    refreshOperations()
                    if (recordInHistory) refreshRuns()
                }
                is OperationOutcome.Failed -> {
                    onFailure(outcome.failure)
                    if (feedbackDestination != null) {
                        updateOperationFeedback(
                            feedbackDestination,
                            request,
                            startedAt,
                            OperationResultUiState.Failed(outcome.failure),
                        )
                    }
                    refreshOperations()
                }
                is OperationOutcome.CancellationAccepted -> refreshOperations()
            }
        }
    }

    private fun updateOperationFeedback(
        destination: BkxDestination,
        request: BridgeRequestEnvelope,
        startedAt: Long,
        result: OperationResultUiState,
    ) {
        val finishedAt = System.currentTimeMillis()
        _state.update { current ->
            current.copy(
                operationResult = result,
                operationFeedbackByRequest = current.operationFeedbackByRequest + (
                    OperationFeedbackKey(destination, request.requestId) to OperationSurfaceFeedback(
                        requestId = request.requestId,
                        operation = request.operation,
                        startedAtEpochMillis = startedAt,
                        result = result,
                        completedAtEpochMillis = finishedAt,
                    )
                ),
                operationFeedback = current.operationFeedback + (
                    destination to OperationSurfaceFeedback(
                        requestId = request.requestId,
                        operation = request.operation,
                        startedAtEpochMillis = startedAt,
                        result = result,
                        completedAtEpochMillis = finishedAt,
                    )
                ),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), operationResultMessage(request.operation, result)),
            )
        }
    }

    private fun operationLabelForMessage(operation: String): String = when (operation) {
        "backup.create" -> "Backup"
        "archive.verify" -> "Archive verification"
        "restore.extract" -> "Restore"
        "transfer.run" -> "Transfer"
        "jobs.run" -> "Saved job"
        "jobs.plan" -> "Job plan"
        "repository.init" -> "Repository initialization"
        "repository.check" -> "Repository check"
        "repository.prune" -> "Repository prune"
        "retention.apply" -> "Retention"
        "snapshots.restore" -> "Snapshot restore"
        "snapshots.forget" -> "Snapshot removal"
        else -> "BKX operation"
    }

    private fun operationResultMessage(operation: String, result: OperationResultUiState): String = when (result) {
        OperationResultUiState.NotStarted -> "${operationLabelForMessage(operation)} started"
        is OperationResultUiState.Success -> "${operationLabelForMessage(operation)} completed"
        is OperationResultUiState.Cancelled -> "${operationLabelForMessage(operation)} cancelled"
        is OperationResultUiState.Failed -> "${operationLabelForMessage(operation)} failed: ${result.failure.title}"
    }

    private fun submitOperationCancellation(event: BkxHomeEvent.SubmitOperationCancellation) {
        viewModelScope.launch {
            when (val outcome = operationCoordinator.cancel(event.requestId, event.cancelRequestId)) {
                is OperationOutcome.Failed -> {
                    _state.update { current -> current.copy(operationResult = OperationResultUiState.Failed(outcome.failure)) }
                }
                else -> Unit
            }
            refreshOperations()
        }
    }

    private fun openFilesystemBrowser(requestedTarget: FilesystemSelectionTarget, initialPath: String, editorKey: String?) {
        val mode = _state.value.transfer.draft.mode
        val target = when {
            requestedTarget == FilesystemSelectionTarget.TransferSource && mode == com.mikeyphw.bkx.android.core.transfer.TransferMode.Push -> FilesystemSelectionTarget.TransferPushSource
            requestedTarget == FilesystemSelectionTarget.TransferDestination && mode == com.mikeyphw.bkx.android.core.transfer.TransferMode.Pull -> FilesystemSelectionTarget.TransferPullDestination
            else -> requestedTarget
        }
        if (target.editor != !editorKey.isNullOrBlank()) return
        val boundary = GoogleDriveRcloneConfig.rootUri.takeIf { target == FilesystemSelectionTarget.RepositoryManagedDrive }
        if (boundary != null && !_state.value.googleDrive.connected) return
        pickerPreferenceStore?.clearInterrupted(_state.value.filesystemBrowser.requestId)
        val path = StoragePickerPolicy.initialBrowsePath(target, initialPath, boundary)
        val folderOnlyOverride = if (target == FilesystemSelectionTarget.TransferSource && _state.value.transfer.draft.mode == com.mikeyphw.bkx.android.core.transfer.TransferMode.Sync) true else null
        filesystemPickerSequence.incrementAndGet()
        invalidateFilesystemListing()
        _state.update { current ->
            current.copy(editorStorageSelection = null, filesystemBrowser = FilesystemBrowserUiState(
                open = true, target = target, currentPath = path, loading = path.isNotEmpty(), folderOnlyOverride = folderOnlyOverride,
                showHidden = filesystemShowHiddenPreference,
                requestId = "storage-picker-${java.util.UUID.randomUUID()}", editorKey = editorKey, boundary = boundary,
            ))
        }
        readStorageLibrary()
        val removablePath = RemovableVolumePolicy.isObservedVolumePath(path)
        refreshStorageCatalog(reloadCurrent = removablePath)
        if (path.isNotEmpty() && !removablePath) loadFilesystem(path)
    }

    private fun storageRequestActive(requestId: String): Boolean = _state.value.filesystemBrowser.let { it.open && it.requestId == requestId }

    private fun readStorageLibrary() = changeStorageLibrary(null)

    /** Serialize persistence and publication: a stale read cannot overwrite a later mutation. */
    private fun changeStorageLibrary(transform: ((StorageLibrary) -> StorageLibrary)?) {
        val store = storageLibraryStore ?: return
        viewModelScope.launch {
            storageLibraryMutex.withLock {
                try {
                    val value = withContext(Dispatchers.IO) { if (transform == null) store.read() else store.update(transform) }
                    _state.update { it.copy(storageLibrary = value, storageLibraryReady = true, storageLibraryError = null) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    _state.update { it.copy(storageLibraryReady = false, storageLibraryError = "Could not read or update the private storage library. No access permission was changed.") }
                }
            }
        }
    }

    private fun rememberStorageVisit(ref: StorageLocationRef?) {
        if (ref == null) return
        val now = System.currentTimeMillis().coerceAtLeast(0L)
        changeStorageLibrary { it.visit(ref, now) }
    }

    private fun rememberProviderVisit(uri: String, kind: PickerProviderKind) {
        val persisted = providerStagingPort?.hasPersistedReadGrant(uri) == true
        rememberStorageVisit(StorageLibraryPolicy.provider(uri, kind, persisted))
    }

    private fun pinStorageLocation(requestId: String, providerUri: String?, replace: StorageLocationRef?, expectedRef: StorageLocationRef?) {
        if (!storageRequestActive(requestId)) return
        val current = _state.value
        val browser = current.filesystemBrowser
        val target = browser.target ?: return
        if (!current.storageLibraryReady || current.providerImportInProgress || browser.basketVerificationPending ||
            (replace != null && (replace !in current.storageLibrary.favorites || expectedRef == null)) || browser.catalogRefreshing || browser.volumeVerificationPending) return
        val ref = if (providerUri == null) {
            if (!browser.listingCurrent) return
            StorageLibraryPolicy.folder(browser.currentPath, browser.storageLibraryCatalog)
        } else {
            val choice = browser.choices.singleOrNull { it.path == providerUri && it.enabled } ?: return
            val kind = when (choice.endpoint) {
                is StorageEndpoint.SafTree -> PickerProviderKind.Tree
                is StorageEndpoint.SafDocument -> PickerProviderKind.Document
                else -> return
            }
            StorageLibraryPolicy.provider(providerUri, kind, providerStagingPort?.hasPersistedBookmarkGrant(providerUri, target.destination) == true)
        }
        if (ref == null) {
            _state.update { it.copy(storageLibraryError = "This location has no safe durable identity or persistent grant. Choose another location.") }
            return
        }
        if (expectedRef != null && ref != expectedRef) return
        if (StorageLibraryPolicy.resolve(ref, target, browser.storageLibraryCatalog, browser.boundary, false).status != LocationStatus.ReadyToCheck) {
            _state.update { it.copy(storageLibraryError = "The replacement is not currently available for this picker. Check access again.") }
            return
        }
        if (replace == ref) return
        storageLibraryEditSequence.incrementAndGet()
        changeStorageLibrary { if (replace == null) it.pin(ref) else StorageReferenceRecovery.replace(it, replace, ref) }
    }

    private fun reauthorizeStorageLocation(event: BkxHomeEvent.ReauthorizeStorageLocation) {
        if (!storageRequestActive(event.requestId)) return
        val current = _state.value
        val browser = current.filesystemBrowser
        val target = browser.target ?: return
        if (!current.storageLibraryReady || current.providerImportInProgress || browser.catalogRefreshing ||
            browser.volumeVerificationPending || browser.basketVerificationPending) return
        try {
            StorageReferenceRecovery.requireReauthorization(current.storageLibrary, event.ref, target, event.uris, event.kind,
                event.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
                event.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0,
                event.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
            val port = requireNotNull(providerStagingPort) { "Android permission recovery is unavailable." }
            val kind = if (event.kind == PickerProviderKind.Tree) UserSelectionKind.Tree else UserSelectionKind.Document
            check(port.reauthorizeBookmark(ProviderReadSelection(event.ref.identity, kind, persistable = true), target.destination)) {
                "Android did not retain the required permission."
            }
        } catch (_: Exception) {
            _state.update { it.copy(storageLibraryError = "Could not reauthorize the saved location. Choose the exact saved URI with persistent access, or replace the favorite.") }
            return
        }
        _state.update { it.copy(storageLibraryError = null) }
        // Only refresh observations. Never complete a picker selection, stage content, or open a job.
        refreshStorageCatalog()
    }

    /** Reopen through the same picker routes. Never apply a stale cached grant, path or volume UUID. */
    private fun openStorageLocation(requestId: String, ref: StorageLocationRef, history: StorageHistoryRequest? = null) {
        if (!storageRequestActive(requestId)) return
        val current = _state.value
        val browser = current.filesystemBrowser
        val target = browser.target ?: return
        fun referenceActive(value: BkxHomeUiState): Boolean = if (history != null)
            history.ref == ref && value.filesystemBrowser.navigationHistory.admits(value.filesystemBrowser.copy(catalogRefreshing = false), history)
        else value.storageLibraryReady && StorageReferenceRecovery.contains(value.storageLibrary, ref)
        if (current.providerImportInProgress || browser.catalogRefreshing || browser.volumeVerificationPending ||
            browser.basketVerificationPending || !referenceActive(current)) return
        val catalogGeneration = storageCatalogSequence.incrementAndGet()
        val libraryGeneration = storageLibraryEditSequence.get()
        val listingGeneration = invalidateFilesystemListing()
        val readiness = current.readiness
        _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(catalogRefreshing = true, loading = false, listedPath = null, entries = emptyList(), nextOffset = null)) }
        viewModelScope.launch {
            val fresh = try { storageCatalogProvider(readiness) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { emptyList() }
            if (catalogGeneration != storageCatalogSequence.get() || !storageRequestActive(requestId)) return@launch
            val active = _state.value
            if (active.readiness != readiness || listingGeneration != filesystemListingSequence.get() ||
                (history == null && libraryGeneration != storageLibraryEditSequence.get()) || active.providerImportInProgress ||
                !referenceActive(active)) {
                _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(catalogRefreshing = false)) }
                return@launch
            }
            val catalog = RemovableVolumePolicy.reconcileCatalog(active.filesystemBrowser.storageCatalog, fresh)
            val resolution = if (history != null) StorageNavigationHistory.resolve(ref, target, fresh, browser.boundary)
                else StorageLibraryPolicy.resolve(ref, target, fresh, browser.boundary, false)
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(storageCatalog = catalog, storageLibraryCatalog = fresh, catalogRefreshing = false)) }
            val path = resolution.path
            if (resolution.status != LocationStatus.ReadyToCheck || path == null) {
                _state.update { if (history == null) it.copy(storageLibraryError = resolution.status.description)
                    else it.copy(filesystemBrowser = it.filesystemBrowser.copy(error = resolution.status.description)) }
                return@launch
            }
            _state.update { it.copy(storageLibraryError = null) }
            val kind = resolution.provider
            if (history != null) { if (kind == null) loadFilesystem(path, history = history) }
            else if (kind != null) completeFilesystemProviderSelection(requestId, kind, listOf(path), null)
            else loadFilesystem(path)
        }
    }

    private fun completeFilesystemProviderSelection(requestId: String, kind: PickerProviderKind, uris: List<String>, flags: Int?) {
        val browser = _state.value.filesystemBrowser
        val target = browser.target ?: return
        if (!browser.open || browser.requestId != requestId || _state.value.providerImportInProgress) return
        fun reject(message: String) {
            onEvent(BkxHomeEvent.FilesystemPickerError(requestId, message))
        }
        val multiple = StoragePickerPolicy.allowsMultipleProviderDocuments(target, kind)
        if (uris.isEmpty() || uris.size > MAX_BACKUP_SOURCES || uris.distinct().size != uris.size || (!multiple && uris.size != 1) ||
            uris.any { !StoragePickerPolicy.acceptsProvider(target, kind, it) }) {
            reject("The returned file or folder selection does not match this operation.")
            return
        }
        if (target == FilesystemSelectionTarget.SavedArchiveDestination) {
            val port = providerDestinationPort ?: run { reject("Provider publication is unavailable."); return }
            val owner = browser.editorKey ?: return
            val required = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            if (flags != null && flags and required != required) { reject("Choose a folder with persistent read and write access."); return }
            _state.update { it.copy(providerImportInProgress = true) }
            viewModelScope.launch {
                try {
                    val selection = port.select(uris.single(), flags != null)
                    check(port.discard(selection)) { "Could not release the temporary output lease." }
                    if (_state.value.filesystemBrowser.requestId == requestId) {
                        rememberProviderVisit(selection.uri, PickerProviderKind.Tree)
                        _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState(), editorStorageSelection = EditorStorageSelection(owner, target, selection.uri)) }
                        invalidateFilesystemListing()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { reject(error.message ?: "Could not retain provider output permission.") }
                finally { _state.update { it.copy(providerImportInProgress = false) } }
            }
            return
        }
        if (target == FilesystemSelectionTarget.BackupArchiveDestination) {
            if (_state.value.backupPlanning.draft.engine != BackupEngineKind.Bakery || providerDestinationPort == null) {
                reject("Provider destinations are available only for Bakery archive backups.")
                return
            }
            val required = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            if (flags != null && flags and required != required) { reject("Choose a folder that grants persistent read and write access."); return }
            _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
            invalidateFilesystemListing()
            selectProviderDestination(uris.single(), flags != null)
            return
        }
        val port = providerStagingPort ?: run { reject("Provider staging is unavailable."); return }
        if (flags != null && flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
            reject("Android did not grant read access to this selection.")
            return
        }
        // A catalog entry must still have a real OS-owned grant. A fresh result is bound to this picker.
        val persistable = flags != null && flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
        val selectionKind = if (kind == PickerProviderKind.Tree) UserSelectionKind.Tree else UserSelectionKind.Document
        if (flags == null && uris.any { !port.hasPersistedReadGrant(it) }) {
            reject("Provider permission was lost. Pick the files or folder again.")
            return
        }
        if (target == FilesystemSelectionTarget.BackupSource) {
            val existing = _state.value.backupPlanning.draft.sources.filter { it.kind == BackupSourceKind.Filesystem }
            if (existing.size + uris.size > MAX_BACKUP_SOURCES || existing.any { it.originalUri in uris }) {
                reject("This selection contains an existing source or exceeds the source limit.")
                return
            }
        }
        // Persist immediately, while the picker grant is valid. No write permissions are acquired.
        val prepared = runCatching { uris.map { port.prepareReadSelection(ProviderReadSelection(it, selectionKind, persistable)) } }
        if (prepared.isFailure) { reject("Could not retain provider read access: ${prepared.exceptionOrNull()?.message.orEmpty()}"); return }
        // These are persisted selections, not proof of provider I/O or successful backup.
        uris.forEach { rememberProviderVisit(it, kind) }
        if (target == FilesystemSelectionTarget.SavedArchiveSource) {
            val owner = browser.editorKey ?: return
            if (!port.hasPersistedReadGrant(uris.single())) { reject("Saved jobs require a persistent read grant. Select a persistable document or folder."); return }
            _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState(), editorStorageSelection = EditorStorageSelection(owner, target, uris.single())) }
            invalidateFilesystemListing()
            return
        }
        _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
        invalidateFilesystemListing()
        when (target) {
            FilesystemSelectionTarget.BackupSource -> importProviderBackupSources(uris, selectionKind)
            FilesystemSelectionTarget.Archive -> importProviderArchive(uris.single())
            FilesystemSelectionTarget.TransferSource, FilesystemSelectionTarget.TransferPushSource -> importProviderTransferTree(uris.single())
            else -> Unit
        }
    }

    private fun refreshStorageCatalog(mediaChanged: Boolean = false, reloadCurrent: Boolean = false) {
        val browser = _state.value.filesystemBrowser
        if (!browser.open) return
        val generation = storageCatalogSequence.incrementAndGet()
        val readiness = _state.value.readiness
        val requestId = browser.requestId
        val affected = mediaChanged && RemovableVolumePolicy.isObservedVolumePath(browser.currentPath)
        if (affected) invalidateFilesystemListing()
        val listingAtStart = filesystemListingSequence.get()
        _state.update { current ->
            val old = current.filesystemBrowser
            current.copy(filesystemBrowser = if (affected) old.copy(
                catalogRefreshing = true, volumeVerificationPending = false, entries = emptyList(),
                loading = false, listedPath = null, nextOffset = null,
                error = "Removable storage changed. Reopen the folder after refreshing locations.",
            ) else old.copy(catalogRefreshing = true))
        }
        viewModelScope.launch {
            val fresh = try {
                storageCatalogProvider(readiness)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Failed discovery must not preserve a positive removable-volume observation.
                emptyList()
            }
            if (generation != storageCatalogSequence.get()) return@launch
            val current = _state.value
            val active = current.filesystemBrowser
            if (!active.open || active.requestId != requestId || current.readiness != readiness) return@launch
            val catalog = RemovableVolumePolicy.reconcileCatalog(active.storageCatalog, fresh)
            val before = RemovableVolumePolicy.observedSelection(active.currentPath, active.storageCatalog)
            val after = RemovableVolumePolicy.observedSelection(active.currentPath, catalog)
            val changed = !RemovableVolumePolicy.sameAccess(before, after)
            val reload = reloadCurrent && active.currentPath == browser.currentPath && listingAtStart == filesystemListingSequence.get()
            val initialDiscovery = reload && before == null && active.listedPath == null && !mediaChanged
            val invalidate = changed && !initialDiscovery
            if (invalidate) invalidateFilesystemListing()
            _state.update { state ->
                val updated = state.filesystemBrowser.copy(storageCatalog = catalog, storageLibraryCatalog = fresh, catalogRefreshing = false)
                state.copy(filesystemBrowser = if (invalidate) updated.copy(
                    entries = emptyList(), loading = false, listedPath = null, nextOffset = null, volumeVerificationPending = false,
                    error = "Removable storage identity or access changed. Reopen the folder.",
                ) else updated)
            }
            if (reload && !invalidate && !mediaChanged && active.currentPath.isNotBlank()) loadFilesystem(active.currentPath)
        }
    }

    private fun loadFilesystem(path: String, offset: Int = 0, history: StorageHistoryRequest? = null, projection: String? = null, replay: Boolean = false,
        legacyCriteria: DirectoryProjectionCriteria? = null, legacyWire: String = "", requestedCriteria: DirectoryProjectionCriteria? = null) {
        val browser = _state.value.filesystemBrowser
        val target = browser.target ?: return
        if (!browser.open) return
        if (history != null) {
            if (offset != 0 || !browser.navigationHistory.admits(browser, history)) return
            if (!StoragePathIdentity.sameReference(StorageNavigationHistory.reference(browser, path), history.ref)) {
                _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(error = "The history location changed. Choose it again from storage locations.")) }
                return
            }
        }
        if (!StoragePickerPolicy.acceptsPath(target, path, browser.boundary)) {
            invalidateFilesystemListing()
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(error = "Choose an allowed absolute path or configured remote.", loading = false, listedPath = null, entries = emptyList(), nextOffset = null)) }
            return
        }
        if (RemovableVolumePolicy.isObservedVolumePath(path) && browser.catalogRefreshing) return
        val mount = RemovableVolumePolicy.observedSelection(path, browser.storageCatalog)
        val privilegedIdentity = (mount?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity
        if ((RemovableVolumePolicy.isPrivilegedVolumePath(path) && privilegedIdentity == null) ||
            (RemovableVolumePolicy.isObservedVolumePath(path) && !RemovableVolumePolicy.usable(mount, destination = false))) {
            invalidateFilesystemListing()
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(currentPath = path, entries = emptyList(), loading = false,
                listedPath = null, nextOffset = null, volumeVerificationPending = false, error = "This removable volume is not currently accessible. Refresh locations or choose another route.")) }
            return
        }
        val continuation = offset != 0 || replay
        if (continuation && (browser.basketVerificationPending || !browser.listingCurrent || browser.currentPath != path ||
                (if (replay) browser.previousWindowRequest()?.offset else browser.nextOffset) != offset)) return
        val sequence = invalidateFilesystemListing(preserveLegacy = continuation && legacyCapture != null)
        if (!continuation && legacyCriteria != null) legacyCapture = LegacyCapture(legacyCriteria, legacyWire)
        val capture = legacyCapture
        if (continuation && browser.localProjectionComplete) {
            readLocalProjectionPage(browser, capture, offset, replay, sequence)
            return
        }
        val requestProjection = if (capture != null) "" else if (continuation) browser.listingProjection else projection.orEmpty()
        val pageSize = if (continuation) browser.listingPageSize else if (capture != null) FilesystemPaginationPolicy.LEGACY_PROJECTION_PAGE_SIZE else FilesystemPaginationPolicy.PAGE_SIZE
        val windowPlan = FilesystemPaginationPolicy.windowPlan(browser, offset, continuation, replay)
        val previousTotal = browser.listingTotal.takeIf { continuation }
        val previousResolvedPath = browser.listingResolvedPath.takeIf { continuation }
        val previousVersion = browser.listingVersion.takeIf { continuation }
        // A snapshot is scoped to this directory generation, not to individual requests.
        val snapshotId = if (!continuation)
            java.util.UUID.randomUUID().toString() else browser.listingSnapshotId
        if (continuation && snapshotId == null) {
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(
                loading = false, error = "Directory snapshot expired. Refresh the folder.", listedPath = null, nextOffset = null)) }
            return
        }
        _state.update { current -> current.copy(filesystemBrowser = current.filesystemBrowser.copy(currentPath = path, entries = if (continuation) browser.entries else emptyList(), loading = true, error = null, listedPath = null, nextOffset = null,
            volumeVerificationPending = false, listingTotal = previousTotal, listingSnapshotId = snapshotId, listingResolvedPath = previousResolvedPath,
            listingVersion = if (continuation || projection != null) browser.listingVersion else 0, listingPageSize = pageSize,
            listingProjection = capture?.wire ?: requestProjection, projectionLoading = projection != null || capture != null, projectionPaused = false, windowStarts = if (continuation) browser.windowStarts else listOf(0),
            windowPageCount = if (continuation) browser.windowPageCount else 0,
            requestedProjectionCriteria = if (continuation) browser.requestedProjectionCriteria else capture?.criteria ?: requestedCriteria,
            localProjectionCriteria = capture?.criteria, localProjectionComplete = false,
            legacyWindowed = continuation && browser.legacyWindowed,
            legacyIdentities = if (continuation) browser.legacyIdentities else LegacyDirectoryLedger.empty(),
            loadingPage = if (replay) browser.previousWindowRequest() else browser.nextPageRequest().takeIf { continuation })) }
        val listingReadinessGeneration = readinessSequence.get()
        val requestEntityId = filesystemEntityId(path, browser.showHidden)
        val request = BridgeRequestEnvelope(
            requestId = "filesystem-list-${java.util.UUID.randomUUID()}",
            operation = "filesystem.list",
            payload = buildJsonObject {
                put("path", path)
                put("show_hidden", browser.showHidden)
                put("limit", pageSize)
                put("offset", offset)
                put("directory_page_metadata", true)
                // New generations negotiate v2. Legacy generations stay on their original protocol.
                // A legacy capture intentionally negotiates the fixed-page dialect.
                // A runtime upgraded mid-session must not return an unfiltered v2 window
                // and give it selection authority while a projection is requested.
                if (capture == null && (!continuation || previousVersion == 2)) put("directory_adaptive_pages", true)
                if (requestProjection.isNotEmpty()) put("directory_projection", requestProjection)
                if (replay) put("directory_replay", true)
                if (snapshotId != null) put("directory_snapshot_id", snapshotId)
                if (privilegedIdentity != null) put(RemovableVolumePolicy.PRIVILEGED_IDENTITY_FIELD, privilegedIdentity)
            },
        )
        fun currentRequest(): Boolean = sequence == filesystemListingSequence.get() &&
            listingReadinessGeneration == readinessSequence.get() && currentFilesystemEntityId() == requestEntityId
        fun failed(message: String) {
            if (currentRequest()) {
                activeResponseBindings.remove(request.requestId)
                filesystemListingBindingId = null
                releaseLegacyCapture()
                _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(entries = emptyList(), loading = false, error = message, listedPath = null, nextOffset = null, loadingPage = null, projectionLoading = false, localProjectionComplete = false)) }
            }
        }
        bindResponse(request, BkxBoundEntityKind.FilesystemPath, requestEntityId)
        filesystemListingBindingId = request.requestId
        executeRequest(request, recordInHistory = false, deliverFailureResults = true,
            beforeDispatch = ::currentRequest, onFailure = { failed(it.message) }) { result ->
            if (!currentRequest() || result.requestId != request.requestId ||
                !acceptActiveBinding(result.requestId, BkxBoundEntityKind.FilesystemPath, requestEntityId, currentFilesystemEntityId())) return@executeRequest
            filesystemListingBindingId = null
            if (result.status == BridgeResultStatus.Success) {
                val page = FilesystemPaginationPolicy.readPage(offset, result.artifacts.size, result.summary, previousTotal, path,
                    browser.showHidden, snapshotId, privilegedIdentity, previousResolvedPath, result.directoryPage, requestProjection, previousVersion, replay, pageSize)
                if (page == null) {
                    if (FilesystemPaginationPolicy.legacyProjectionFallback(offset, result.artifacts.size, result.summary, path,
                            browser.showHidden, snapshotId, privilegedIdentity, result.directoryPage, requestProjection, previousVersion, replay, pageSize)) {
                        // The old runtime ignored the projection. Preserve the exact user
                        // criteria in a fresh fixed-page capture; never publish raw rows or
                        // depend on a later Compose effect to restore selection constraints.
                        val criteria = requestedCriteria?.takeIf { it.wire() == requestProjection }
                        if (criteria == null) failed("The runtime changed and the directory projection cannot be restored. Reapply the search.")
                        else loadFilesystem(path, legacyCriteria = criteria, legacyWire = requestProjection)
                        return@executeRequest
                    }
                    failed("The directory listing changed or pagination was inconsistent. Reopen the folder to search again.")
                    return@executeRequest
                }
                if (capture != null && page.version == 2) {
                    failed("The runtime returned an unexpected adaptive page during a fixed-page projection. Reopen the folder.")
                    return@executeRequest
                }
                // Keep page conversion and accumulated-list merging off the UI dispatcher.
                // A new request cancels this presentation job and only its own engine listing.
                filesystemPresentationJob = viewModelScope.launch {
                    val admittedAndProjection = try { withContext(Dispatchers.IO) {
                        val pageEntries = ArrayList<FilesystemBrowserEntry>(result.artifacts.size)
                        val identityRows = ArrayList<FilesystemBrowserEntry>(result.artifacts.size)
                        for (artifact in result.artifacts) {
                            ensureActive()
                            val entry = FilesystemBrowserEntry(
                                path = artifact.path,
                                name = directoryListingName(artifact.path),
                                kind = when (artifact.label) {
                                    "directory" -> FilesystemEntryKind.Directory
                                    "file" -> FilesystemEntryKind.File
                                    "symlink" -> FilesystemEntryKind.Symlink
                                    "special" -> FilesystemEntryKind.Special
                                    else -> FilesystemEntryKind.Unreadable
                                },
                                sizeBytes = artifact.sizeBytes,
                                modifiedAtEpochMillis = artifact.modifiedAtEpochMillis,
                            )
                            identityRows.add(entry)
                            if (StoragePickerPolicy.acceptsPath(target, artifact.path, browser.boundary)) pageEntries.add(entry)
                        }
                        val admitted = FilesystemPaginationPolicy.admitWindow(browser, page, offset, continuation, windowPlan, pageEntries,
                            identityRows = identityRows, trackLegacyIdentities = capture == null) { ensureActive() }
                        val projected = if (capture != null && page.version != 2 && admitted.window != null) {
                            val index = capture.index ?: LegacyDirectoryProjection(File(requestBaseDirectoryPath, "directory-index"), capture.criteria).also { capture.index = it }
                            index.append(pageEntries, identityRows) { ensureActive() }
                            if (page.nextOffset == null) index.finish { ensureActive() } else null
                        } else null
                        admitted to projected
                    } } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        failed("Could not build the bounded directory index. Retry the folder or narrow the search.")
                        return@launch
                    }
                    val (admitted, projected) = admittedAndProjection
                    // Generation, readiness and path may have changed during conversion.
                    if (!currentRequest()) return@launch
                    if (admitted.textExceeded) {
                        failed("This older engine exceeded the bounded directory text budget. Update the engine to browse this folder.")
                        return@launch
                    }
                    val window = admitted.window
                    if (window == null) {
                        failed("The directory returned duplicate or out-of-folder entry identities. Reopen the folder to obtain a fresh listing.")
                        return@launch
                    }
                    val observed = _state.value.filesystemBrowser
                    val ref = if (!continuation) StorageNavigationHistory.reference(observed, path) else null
                    val nextHistory = when {
                        continuation -> observed.navigationHistory
                        history != null -> {
                            if (!StoragePathIdentity.sameReference(ref, history.ref) || observed.navigationHistory.entries.getOrNull(history.index) != history.ref ||
                                observed.requestId != history.requestId) {
                                failed("The history location changed. Choose it again from storage locations.")
                                return@launch
                            }
                            observed.navigationHistory.arrived(history, ref)
                        }
                        else -> observed.navigationHistory.record(ref)
                    }
                    val local = capture != null && page.version != 2
                    if (capture != null && !local) releaseLegacyCapture()
                    _state.update { current -> current.copy(filesystemBrowser = current.filesystemBrowser.copy(
                        entries = if (local) projected?.entries.orEmpty() else window.entries, loading = false, error = null, listedPath = path,
                        nextOffset = if (projected != null) projected.next else page.nextOffset, listingRevision = sequence,
                        listingTotal = projected?.total ?: page.total, listingResolvedPath = page.resolvedPath,
                        navigationHistory = nextHistory, loadingPage = null, listingVersion = page.version,
                        listingProjection = if (local) capture!!.wire else requestProjection,
                        localProjectionCriteria = if (local) capture!!.criteria else null, localProjectionComplete = projected != null,
                        projectionLoading = local && projected == null,
                        windowStarts = if (projected != null) listOf(0) else window.plan.starts,
                        windowPageCount = if (projected != null) 1 else window.plan.count,
                        legacyWindowed = !local && window.legacyWindowed,
                        legacyIdentities = if (projected != null) LegacyDirectoryLedger.empty() else window.legacyIdentities)) }
                    if (local && projected == null) {
                        // All preceding raw pages have been validated; the UI cannot select
                        // partial projection rows. Only the internal raw continuation may run.
                        val next = page.nextOffset
                        if (next == null) failed("Could not finish the directory projection.")
                        else if (RemovableVolumePolicy.isObservedVolumePath(path) && _state.value.filesystemBrowser.catalogRefreshing)
                            failed("Storage access is being refreshed. Reopen the folder to restart the projection.")
                        else loadFilesystem(path, next)
                        return@launch
                    }
                    val latest = _state.value.filesystemBrowser
                    if (!continuation && (!RemovableVolumePolicy.isObservedVolumePath(path) || !latest.catalogRefreshing)) {
                        rememberStorageVisit(StorageLibraryPolicy.folder(path, latest.storageLibraryCatalog))
                    }
                }
            } else {
                failed(result.summary.ifBlank { "Could not list this path." })
            }
        }
    }

    private fun readLocalProjectionPage(browser: FilesystemBrowserUiState, capture: LegacyCapture?, offset: Int, replay: Boolean, sequence: Long) {
        val index = capture?.index
        val generation = readinessSequence.get()
        val entity = filesystemEntityId(browser.currentPath, browser.showHidden)
        fun current() = sequence == filesystemListingSequence.get() && generation == readinessSequence.get() &&
            currentFilesystemEntityId() == entity && legacyCapture === capture
        val plan = FilesystemPaginationPolicy.windowPlan(browser, offset, true, replay)
        _state.update { it.copy(filesystemBrowser = browser.copy(loading = true, listedPath = null, nextOffset = null,
            loadingPage = if (replay) browser.previousWindowRequest() else browser.nextPageRequest())) }
        filesystemPresentationJob = viewModelScope.launch {
            val page = try { withContext(Dispatchers.IO) { requireNotNull(index).page(offset) { ensureActive() } } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            if (!current()) return@launch
            if (page == null || page.total != browser.listingTotal) {
                releaseLegacyCapture()
                _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(entries = emptyList(), loading = false,
                    listedPath = null, nextOffset = null, loadingPage = null, localProjectionComplete = false,
                    error = "Could not read the saved directory projection. Reopen the folder.")) }
                return@launch
            }
            _state.update { state -> state.copy(filesystemBrowser = state.filesystemBrowser.copy(entries = page.entries,
                loading = false, listedPath = browser.currentPath, nextOffset = page.next, listingRevision = sequence,
                loadingPage = null, windowStarts = plan.starts, windowPageCount = plan.count)) }
        }
    }

    private fun directoryListingName(path: String): String = if (path.startsWith("rclone://", ignoreCase = true))
        java.net.URI(path.replace(" ", "%20")).path.orEmpty().substringAfterLast('/') else path.substringAfterLast('/')

    private fun createFilesystemFolder(name: String) {
        val browser = _state.value.filesystemBrowser
        val clean = name.trim()
        if (!browser.listingCurrent || !browser.isRemote || browser.target?.destination != true || !browser.folderOnly || clean.isBlank() || clean == "." || clean == ".." || clean.any { it == '/' || it == '\\' || it.isISOControl() }) return
        val sequence = invalidateFilesystemListing()
        val request = BridgeRequestEnvelope(
            requestId = nextRequestId("filesystem-mkdir"),
            operation = "filesystem.mkdir",
            payload = buildJsonObject { put("path", browser.currentPath); put("name", clean) },
        )
        _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(loading = true, error = null, listedPath = null, entries = emptyList(), nextOffset = null)) }
        fun active() = sequence == filesystemListingSequence.get() && _state.value.filesystemBrowser.requestId == browser.requestId
        fun failed(message: String) {
            if (active()) _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(loading = false, error = message)) }
        }
        executeRequest(request, recordInHistory = false, deliverFailureResults = true, onFailure = { failed(it.message) }) { result ->
            if (!active()) return@executeRequest
            if (result.status == BridgeResultStatus.Success) loadFilesystem(browser.currentPath)
            else failed(result.summary.ifBlank { "Could not create folder." })
        }
    }

    private fun selectNativeBackupBatch(batch: com.mikeyphw.bkx.android.core.files.NativeBackupBatch) {
        val current = _state.value
        if (!storageRequestActive(batch.requestId) || current.providerImportInProgress || current.filesystemBrowser.basketVerificationPending) return
        val policy = com.mikeyphw.bkx.android.core.files.NativeBackupBatchPolicy
        val draft = current.backupPlanning.draft
        val selected = runCatching { policy.prepareBasket(current.filesystemBrowser, draft, batch) }.getOrElse { error ->
            _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(basketValidationError = error.message ?: "Invalid source selection.")) }
            return
        }
        val generation = filesystemListingSequence.get()
        val readinessGeneration = readinessSequence.get()
        val catalogGeneration = storageCatalogSequence.get()
        fun active(): Boolean = storageRequestActive(batch.requestId) && generation == filesystemListingSequence.get() &&
            readinessGeneration == readinessSequence.get() && catalogGeneration == storageCatalogSequence.get() &&
            _state.value.backupPlanning.draft == draft && !_state.value.providerImportInProgress
        _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(basketVerificationPending = true, basketValidationError = null)) }
        filesystemBasketValidationJob = viewModelScope.launch {
            try {
                val observations = mutableListOf<FilesystemBrowserEntry>()
                for (entry in selected) {
                    if (!active()) return@launch
                    val request = BridgeRequestEnvelope(requestId = nextRequestId("basket-stat"), operation = "filesystem.stat",
                        payload = buildJsonObject { put("path", entry.path) })
                    val outcome = operationCoordinator.execute(request, recordInHistory = false, manageForeground = false)
                    if (!active()) return@launch
                    val result = (outcome as? OperationOutcome.Completed)?.result
                    val artifact = result?.artifacts?.singleOrNull()
                    val expectedDirectory = entry.kind == FilesystemEntryKind.Directory
                    val expectedLabel = if (expectedDirectory) "directory" else "file"
                    require(result != null && result.requestId == request.requestId && result.status == BridgeResultStatus.Success && artifact != null && artifact.label == expectedLabel && StoragePathIdentity.same(entry.path, artifact.path)) {
                        "Could not verify ${entry.name}. Remove it or select it again."
                    }
                    val verified = requireNotNull(artifact)
                    require(com.mikeyphw.bkx.android.core.files.NativeSelectionBasket.matchesEntryObservation(entry.path, entry.sizeBytes, entry.modifiedAtEpochMillis,
                        expectedDirectory, verified.path, verified.label == "directory", verified.sizeBytes, verified.modifiedAtEpochMillis)) { "${entry.name} changed. Remove it and select it again." }
                    observations += entry.copy(path = verified.path, sizeBytes = verified.sizeBytes, modifiedAtEpochMillis = verified.modifiedAtEpochMillis)
                }
                if (!active()) return@launch
                val next = policy.applyVerifiedBasket(_state.value.filesystemBrowser.copy(basketVerificationPending = false), draft, batch, observations)
                // No partial draft changes. Invalidation precedes the ordinary draft update.
                filesystemBasketValidationJob = null
                invalidateFilesystemListing()
                onEvent(BkxHomeEvent.UpdateBackupDraft(next))
                pickerPreferenceStore?.clearInterrupted(batch.requestId)
                _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (active()) _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(basketValidationError = error.message ?: "Unable to verify the selected sources.")) }
            } finally {
                if (storageRequestActive(batch.requestId) && generation == filesystemListingSequence.get()) {
                    filesystemBasketValidationJob = null
                    _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(basketVerificationPending = false)) }
                }
            }
        }
    }

    private fun selectFilesystemPath(path: String, isDirectory: Boolean) {
        val browser = _state.value.filesystemBrowser
        if (browser.basketVerificationPending) return
        val target = browser.target ?: return
        if (!browser.canSelect(path, isDirectory)) return
        if (!RemovableVolumePolicy.isObservedVolumePath(path)) {
            commitFilesystemSelection(path, isDirectory)
            return
        }
        // Selection from a removable path is rechecked against a fresh owning-route observation,
        // not just the old listing. Never silently accept a replacement volume at the same path.
        val before = RemovableVolumePolicy.observedSelection(path, browser.storageCatalog)
        val sequence = invalidateFilesystemListing()
        val readiness = _state.value.readiness
        val catalogGeneration = storageCatalogSequence.get()
        _state.update { it.copy(filesystemBrowser = it.filesystemBrowser.copy(volumeVerificationPending = true)) }
        viewModelScope.launch {
            val fresh = try {
                storageCatalogProvider(readiness)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val current = _state.value
            val active = current.filesystemBrowser
            if (sequence != filesystemListingSequence.get() || active.requestId != browser.requestId || !active.open || current.readiness != readiness) return@launch
            val generationMatches = catalogGeneration == storageCatalogSequence.get()
            val catalog = if (generationMatches) RemovableVolumePolicy.reconcileCatalog(active.storageCatalog, fresh.orEmpty()) else active.storageCatalog
            val after = RemovableVolumePolicy.observedSelection(path, catalog)
            val valid = fresh != null && generationMatches &&
                RemovableVolumePolicy.sameAccess(before, after) &&
                RemovableVolumePolicy.usable(after, target.destination)
            val privilegedIdentity = (after?.endpoint as? StorageEndpoint.RemovableVolume)?.mountIdentity
            val needsPrivilegedCheck = RemovableVolumePolicy.isPrivilegedVolumePath(path)
            val eligible = valid && (!needsPrivilegedCheck || privilegedIdentity != null)
            fun finish(verified: Boolean) {
                val latest = _state.value
                if (sequence != filesystemListingSequence.get() || latest.filesystemBrowser.requestId != browser.requestId ||
                    !latest.filesystemBrowser.open || latest.readiness != readiness) return
                if (catalogGeneration != storageCatalogSequence.get()) {
                    _state.update { state -> state.copy(filesystemBrowser = state.filesystemBrowser.copy(volumeVerificationPending = false, entries = emptyList(), listedPath = null, loading = false, nextOffset = null, error = "Removable storage changed. Reopen the folder.")) }
                    return
                }
                _state.update { state ->
                    val updated = state.filesystemBrowser.copy(storageCatalog = catalog, storageLibraryCatalog = fresh.orEmpty(), volumeVerificationPending = false)
                    state.copy(filesystemBrowser = if (verified) updated else updated.copy(
                        entries = emptyList(), loading = false, listedPath = null, nextOffset = null,
                        error = "Removable storage changed or could not be verified. Reopen the folder before selecting it.",
                    ))
                }
                if (verified) commitFilesystemSelection(path, isDirectory)
            }
            if (!eligible || !needsPrivilegedCheck || privilegedIdentity == null) {
                // A refresh can invalidate the original selection while its catalog request is in flight.
                if (!generationMatches) {
                    _state.update { state -> state.copy(filesystemBrowser = state.filesystemBrowser.copy(
                        volumeVerificationPending = false, entries = emptyList(), loading = false, listedPath = null, nextOffset = null,
                        error = "Removable storage changed. Reopen the folder.")) }
                } else finish(eligible)
            } else {
                val request = BridgeRequestEnvelope(requestId = nextRequestId("mount-selection"), operation = "filesystem.stat", payload = buildJsonObject {
                    put("path", path)
                    put(RemovableVolumePolicy.PRIVILEGED_IDENTITY_FIELD, privilegedIdentity)
                    put("privileged_mount_write", target.destination)
                })
                executeRequest(request, recordInHistory = false, deliverFailureResults = true, onFailure = { finish(false) }) { result ->
                    val artifact = result.artifacts.singleOrNull()
                    finish(result.status == BridgeResultStatus.Success && artifact != null && artifact.path == path &&
                        artifact.label == (if (isDirectory) "directory" else "file"))
                }
            }
        }
    }

    private fun commitFilesystemSelection(path: String, isDirectory: Boolean) {
        val browser = _state.value.filesystemBrowser
        val target = browser.target ?: return
        if (!browser.canSelect(path, isDirectory)) return
        invalidateFilesystemListing()
        when (target) {
            FilesystemSelectionTarget.BackupSource -> {
                if (!addBackupSources(listOf(BackupSourceSelection("path:$path", filesystemDisplayName(path), path)))) return
            }
            FilesystemSelectionTarget.BackupDestination, FilesystemSelectionTarget.BackupArchiveDestination -> {
                val draft = _state.value.backupPlanning.draft
                onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(destination = BackupDestinationSelection("path-${path.hashCode()}", filesystemDisplayName(path), path))))
            }
            FilesystemSelectionTarget.ChrootImportArchive -> {
                if (isDirectory) { loadFilesystem(path); return }
                invalidateChrootImportPreview { copy(sourceLocation = path, preview = null, confirmationArmed = false, error = null) }
            }
            FilesystemSelectionTarget.Archive -> {
                if (isDirectory) { loadFilesystem(path); return }
                val archive = archiveLocation(path)
                _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
                loadArchiveDetails(archive)
                return
            }
            FilesystemSelectionTarget.RestoreDestination -> {
                val draft = _state.value.restore.draft
                onEvent(BkxHomeEvent.UpdateRestoreDraft(draft.copy(destination = RestoreDestinationSelection("path-${path.hashCode()}", filesystemDisplayName(path), path))))
            }
            FilesystemSelectionTarget.SnapshotRestoreDestination -> {
                onEvent(BkxHomeEvent.SetSnapshotRestoreTarget(path))
            }
            FilesystemSelectionTarget.TransferSource, FilesystemSelectionTarget.TransferPushSource -> {
                val draft = _state.value.transfer.draft
                val remote = path.startsWith("rclone://", ignoreCase = true)
                onEvent(BkxHomeEvent.UpdateTransferDraft(draft.copy(sources = listOf(TransferEndpoint("path-${path.hashCode()}", filesystemDisplayName(path), path, isRemote = remote)))))
            }
            FilesystemSelectionTarget.TransferDestination, FilesystemSelectionTarget.TransferPullDestination -> {
                val draft = _state.value.transfer.draft
                val remote = path.startsWith("rclone://", ignoreCase = true)
                onEvent(BkxHomeEvent.UpdateTransferDraft(draft.copy(destination = TransferEndpoint("path-${path.hashCode()}", filesystemDisplayName(path), path, isRemote = remote))))
            }
            FilesystemSelectionTarget.RepositoryLocal, FilesystemSelectionTarget.RepositoryRemote,
            FilesystemSelectionTarget.RepositoryManagedDrive, FilesystemSelectionTarget.SavedJobSource, FilesystemSelectionTarget.SavedArchiveSource,
            FilesystemSelectionTarget.SavedTransferSource, FilesystemSelectionTarget.SavedTransferSyncSource,
            FilesystemSelectionTarget.SavedJobDestination, FilesystemSelectionTarget.SavedLocalDestination,
            FilesystemSelectionTarget.SavedArchiveDestination -> {
                val key = browser.editorKey ?: return
                val value = try {
                    when {
                        target == FilesystemSelectionTarget.RepositoryManagedDrive -> path.removePrefix("${GoogleDriveRcloneConfig.rootUri}/")
                        target.name.startsWith("Saved") -> com.mikeyphw.bkx.android.core.files.SavedStoragePolicy.persistPath(path, browser.storageLibraryCatalog, target.destination)
                        else -> path
                    }
                } catch (error: Exception) {
                    onEvent(BkxHomeEvent.FilesystemPickerError(browser.requestId, error.message ?: "Storage cannot be saved."))
                    return
                }
                _state.update { it.copy(editorStorageSelection = EditorStorageSelection(key, target, value)) }
            }
        }
        _state.update { it.copy(filesystemBrowser = FilesystemBrowserUiState()) }
    }

    private fun updateChrootImport(transform: ChrootImportUiState.() -> ChrootImportUiState) {
        _state.update { it.copy(chrootImport = it.chrootImport.transform()) }
    }

    private fun invalidateChrootImportPreview(transform: ChrootImportUiState.() -> ChrootImportUiState) {
        val stalePreview = _state.value.chrootImport.preview
        updateChrootImport(transform)
        if (stalePreview != null) {
            val coordinator = chrootctlImportCoordinator ?: return
            viewModelScope.launch {
                val cleaned = runCatching { coordinator.cleanupRetained(stalePreview) }.getOrDefault(false)
                if (!cleaned) {
                    updateChrootImport {
                        copy(
                            retainedStagingId = stalePreview.stagingId,
                            error = error ?: "The previous inspected archive changed, but BKX could not prove its root staging was cleaned. Retry safe cleanup.",
                        )
                    }
                }
            }
        }
    }

    private fun currentChrootImportPlan(): ChrootctlImportPlan {
        val ui = _state.value.chrootImport
        return ChrootctlImportPlan(ui.sourceLocation.trim(), ui.requestedName.trim().ifBlank { null }, ui.conflict, ui.allowLegacyMetadata, ui.strategy)
    }

    private fun previewChrootImport() {
        val coordinator = chrootctlImportCoordinator ?: run { updateChrootImport { copy(error="chrootctl import support is unavailable.") }; return }
        val plan = runCatching { currentChrootImportPlan() }.getOrElse { updateChrootImport { copy(error=it.message) }; return }
        updateChrootImport { copy(loading=true, progressMessage="Acquiring and inspecting archive…", preview=null, confirmationArmed=false, error=null, resultMessage=null) }
        viewModelScope.launch {
            runCatching {
                val acquired=coordinator.acquire(plan) { p -> updateChrootImport { copy(progressMessage=p.message) } }
                coordinator.stageAndPreview(plan, acquired).second
            }.onSuccess { preview -> updateChrootImport { copy(loading=false, progressMessage=null, preview=preview, error=null) } }
             .onFailure { e -> updateChrootImport { copy(loading=false, progressMessage=null, error=e.message ?: "Unable to inspect chroot archive.") } }
        }
    }

    private fun executeChrootImport() {
        val coordinator=chrootctlImportCoordinator ?: return
        val ui=_state.value.chrootImport
        val preview=ui.preview ?: run { updateChrootImport { copy(error="Inspect the archive before importing.") }; return }
        if(!ui.confirmationArmed) { updateChrootImport { copy(error="Confirm the destructive import before continuing.") }; return }
        val plan=runCatching { currentChrootImportPlan() }.getOrElse { updateChrootImport { copy(error=it.message) }; return }
        updateChrootImport { copy(loading=true, error=null, resultMessage=null, progressMessage="Importing through chrootctl…") }
        viewModelScope.launch {
            runCatching { coordinator.import(plan, preview, confirmationGranted=true) { p -> updateChrootImport { copy(progressMessage=p.message) } } }
                .onSuccess { result -> updateChrootImport { copy(loading=false, progressMessage=null, confirmationArmed=false, resultMessage="Imported ${result.name.ifBlank { preview.inspection.suggestedName }} and registered it with chrootctl.", retainedStagingId=result.retainedStagingId, error=null) } }
                .onFailure { e -> updateChrootImport { copy(loading=false, progressMessage=null, confirmationArmed=false, error=e.message ?: "Chroot import failed.") } }
        }
    }

    private fun cleanupChrootImportStaging() {
        val coordinator=chrootctlImportCoordinator ?: return
        val preview=_state.value.chrootImport.preview ?: return
        viewModelScope.launch {
            val ok=runCatching { coordinator.cleanupRetained(preview) }.getOrDefault(false)
            updateChrootImport { if(ok) copy(retainedStagingId=null, resultMessage="Retained import staging cleaned up.") else copy(error="BKX could not prove that retained import staging was safe to remove.") }
        }
    }

    private fun addBackupSources(items: List<BackupSourceSelection>): Boolean {
        val result = runCatching { _state.value.backupPlanning.draft.addSources(items) }
        result.onSuccess { onEvent(BkxHomeEvent.UpdateBackupDraft(it)) }.onFailure { error ->
            _state.update { it.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), error.message ?: "Invalid backup sources.")) }
        }
        return result.isSuccess
    }

    private fun importProviderBackupTree(uri: String) = importProviderBackupSources(listOf(uri), UserSelectionKind.Tree)

    private fun importProviderBackupSources(uris: List<String>, kind: UserSelectionKind) = stageProvider("backup sources", ::currentBackupFingerprint) { isCurrent ->
        val port = requireNotNull(providerStagingPort) { "Provider staging is unavailable." }
        val staged = mutableListOf<ProviderStagedItem>()
        val streams = mutableListOf<com.mikeyphw.bkx.android.core.files.ProviderStreamSelection>()
        val added = mutableListOf<BackupSourceSelection>()
        val draft = _state.value.backupPlanning.draft
        val direct = draft.engine == BackupEngineKind.Bakery && kind == UserSelectionKind.Document &&
            _state.value.settings.rootAccessMode != com.mikeyphw.bkx.android.core.settings.RootAccessMode.Required &&
            draft.sources.none { it.originalUri == null && it.storageEndpoint is com.mikeyphw.bkx.android.core.files.StorageEndpoint.PrivilegedPath }
        var accepted = false
        try {
            var remaining = MAX_PROVIDER_STAGED_BYTES - draft.sources.sumOf { it.providerBytes ?: 0L }
            check(remaining >= 0L) { "Provider selection exceeds the combined read budget." }
            for (uri in uris) {
                if (!isCurrent()) return@stageProvider
                val stream = if (direct) port.inspectStreamingDocument(uri, remaining) else null
                if (stream != null) {
                    streams += stream
                    added += BackupSourceSelection.streaming(stream)
                    remaining -= stream.ref.size
                } else {
                    val item = if (kind == UserSelectionKind.Tree) port.stageTree(uri, remaining) else port.stageDocument(uri, remaining)
                    staged += item
                    added += BackupSourceSelection.provider(item)
                    remaining -= item.bytesCopied
                }
                check(remaining >= 0L) { "Combined provider selection exceeds the size limit." }
            }
            if (!isCurrent()) return@stageProvider
            accepted = addBackupSources(added)
            check(accepted) { "The imported selections could not be added to this backup." }
            _state.update { current -> current.copy(providerImportInProgress = false,
                providerImportMessage = "Selected ${streams.size} directly streamed documents and ${staged.sumOf { it.filesCopied }} staged files. Provider grants remain required.") }
        } finally {
            if (!accepted) withContext(NonCancellable + Dispatchers.IO) {
                streams.forEach { port.releaseStreamingDocument(it.ref.id) }
                check(staged.map { port.releaseStagingLease(it.leaseId) }.all { it }) { "Could not release unused provider staging." }
            }
        }
    }

    private fun stageStreamingBackupSources() = stageProvider("provider documents for staging", ::currentBackupFingerprint) { isCurrent ->
        val port = requireNotNull(providerStagingPort)
        val draft = _state.value.backupPlanning.draft
        val staged = mutableListOf<ProviderStagedItem>()
        var accepted = false
        try {
            var remaining = MAX_PROVIDER_STAGED_BYTES - draft.sources.filter { it.providerStream == null }.sumOf { it.providerBytes ?: 0L }
            val sources = draft.sources.map { item ->
                val stream = item.providerStream
                if (stream == null) item else {
                    if (!isCurrent()) return@stageProvider
                    check(port.lookupStreamingDocument(stream.ref.id) == stream) { "Provider selection expired. Pick the document again." }
                    val copy = port.stageDocument(stream.uri, remaining)
                    staged += copy
                    remaining -= copy.bytesCopied
                    check(remaining >= 0L)
                    BackupSourceSelection.provider(copy)
                }
            }
            if (!isCurrent()) return@stageProvider
            onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(source = sources.firstOrNull(), additionalSources = sources.drop(1))))
            accepted = true
            _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Provider documents staged. Preview the backup again.") }
        } finally {
            if (!accepted) withContext(NonCancellable + Dispatchers.IO) { check(staged.map { port.releaseStagingLease(it.leaseId) }.all { it }) }
        }
    }

    private fun selectProviderDestination(uri: String, persistable: Boolean) = stageProvider("provider destination", ::currentBackupFingerprint) { isCurrent ->
        val port = requireNotNull(providerDestinationPort)
        val selection = port.select(uri, persistable)
        var accepted = false
        try {
            if (!isCurrent()) return@stageProvider
            val draft = _state.value.backupPlanning.draft
            check(draft.engine == BackupEngineKind.Bakery)
            onEvent(BkxHomeEvent.UpdateBackupDraft(draft.copy(destination = BackupDestinationSelection(selection.leaseId, selection.label, selection.stagingDirectory, selection), split = com.mikeyphw.bkx.android.core.backup.BackupSplitPolicy())))
            accepted = true
            rememberProviderVisit(selection.uri, PickerProviderKind.Tree)
            val recovery = selection.recoveryWarnings.take(3).joinToString(" ")
            val detail = if (recovery.isEmpty()) "" else " $recovery" + if (selection.recoveryWarnings.size > 3) " Additional provider records remain pending." else ""
            _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Provider destination selected. The backup will be reopened and verified before success.$detail") }
        } finally {
            if (!accepted) withContext(NonCancellable + Dispatchers.IO) { check(port.discard(selection)) { "Could not release unused output staging." } }
        }
    }

    private fun providerDestinationReady(draft: BackupPlanDraft): Boolean {
        val output = draft.destination?.providerDestination ?: return true
        if (_state.value.settings.rootAccessMode == com.mikeyphw.bkx.android.core.settings.RootAccessMode.Required ||
            draft.sources.any { it.originalUri == null && it.storageEndpoint is com.mikeyphw.bkx.android.core.files.StorageEndpoint.PrivilegedPath }) {
            clearBackupPreviewIfCurrent(draft.fingerprint(), "SAF archive destinations currently require the app-owned local engine route.")
            return false
        }
        if (providerDestinationPort?.ready(output) == true) return true
        clearBackupPreviewIfCurrent(draft.fingerprint(), "Provider permission or temporary output staging expired. Choose the destination again.")
        return false
    }

    private fun providerSourcesReady(draft: BackupPlanDraft): Boolean {
        if (_state.value.providerImportInProgress) return false
        val port = providerStagingPort
        if (draft.sources.any { it.providerStream != null } && (_state.value.settings.rootAccessMode == com.mikeyphw.bkx.android.core.settings.RootAccessMode.Required || draft.sources.any { it.originalUri == null && it.storageEndpoint is com.mikeyphw.bkx.android.core.files.StorageEndpoint.PrivilegedPath })) {
            clearBackupPreviewIfCurrent(draft.fingerprint(), "Stage provider documents before using the privileged engine.")
            return false
        }
        val unavailable = draft.sources.firstOrNull { item ->
            if (item.providerStream != null) port?.lookupStreamingDocument(item.providerStream.ref.id) != item.providerStream
            else if (item.originalUri == null) false else {
                val lease = item.stagingLeaseId
                val path = item.filesystemPath
                val expires = item.stagingExpiresAt
                port == null || lease == null || path == null || expires == null ||
                    !port.validateStagedSource(lease, path, expires) ||
                    (item.providerGrant?.state == UriGrantState.Active && !port.hasPersistedReadGrant(item.originalUri))
            }
        }
        if (unavailable == null) return true
        clearBackupPreviewIfCurrent(draft.fingerprint(), "Provider access or temporary staging for ${unavailable.label} expired. Remove it and pick it again.")
        return false
    }

    private fun importProviderArchive(uri: String) = stageProvider("archive", { currentArchiveId().orEmpty() }) { isCurrent ->
        val port = requireNotNull(providerStagingPort) { "Provider staging is unavailable." }
        if (_state.value.settings.rootAccessMode != com.mikeyphw.bkx.android.core.settings.RootAccessMode.Required) {
            val stream = port.inspectStreamingDocument(uri)
            if (stream != null) {
                if (!isCurrent()) { port.releaseStreamingDocument(stream.ref.id); return@stageProvider }
                _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Selected ${stream.ref.name} for direct provider browsing.") }
                loadArchiveDetails(ArchiveLocation("provider:${stream.ref.id}", stream.ref.name, "", stream))
                return@stageProvider
            }
        }
        val staged = port.stageDocument(uri)
        if (!isCurrent()) {
            val cleaned = withContext(Dispatchers.IO) { port.releaseStagingLease(staged.leaseId) }
            if (!cleaned) error("Selection changed; BKX could not release the unused staging lease.")
            return@stageProvider
        }
        val archive = archiveLocation(staged.stagedPath)
        _state.update { current -> current.copy(providerImportInProgress = false, providerImportMessage = "Imported ${staged.displayName} from the document provider.") }
        loadArchiveDetails(archive)
    }

    private fun importProviderTransferTree(uri: String) = stageProvider("transfer source", ::currentTransferFingerprint) { isCurrent ->
        val port = requireNotNull(providerStagingPort) { "Provider staging is unavailable." }
        val staged = port.stageTree(uri)
        if (!isCurrent()) {
            val cleaned = withContext(Dispatchers.IO) { port.releaseStagingLease(staged.leaseId) }
            if (!cleaned) error("Selection changed; BKX could not release the unused staging lease.")
            return@stageProvider
        }
        val draft = _state.value.transfer.draft
        _state.update { current ->
            current.copy(
                transfer = TransferUiState(draft = draft.copy(sources = listOf(TransferEndpoint("provider-${staged.stagedPath.hashCode()}", staged.displayName, staged.stagedPath)))),
                providerImportInProgress = false,
                providerImportMessage = "Imported ${staged.filesCopied} provider files for transfer.",
            )
        }
    }

    private fun stageProvider(label: String, fingerprint: () -> String, block: suspend (() -> Boolean) -> Unit) {
        if (_state.value.providerImportInProgress) return
        val generation = filesystemPickerSequence.get()
        val route = _state.value.routeGeneration
        val initialFingerprint = fingerprint()
        fun isCurrent() = generation == filesystemPickerSequence.get() && route == _state.value.routeGeneration && fingerprint() == initialFingerprint
        _state.update { it.copy(providerImportInProgress = true, providerImportMessage = "Importing $label…") }
        viewModelScope.launch {
            try {
                block(::isCurrent)
                if (_state.value.providerImportInProgress) _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Selection changed; provider import was discarded.") }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(providerImportInProgress = false) }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(providerImportInProgress = false, providerImportMessage = "Could not import $label: ${error.message ?: error::class.java.simpleName}") }
            }
        }
    }

    private fun refreshGoogleDriveAuthorization(allowConsent: Boolean) {
        val manager = googleDriveAuthorizationManager ?: return
        val readiness = manager.managedRemoteReadiness()
        if (readiness != GoogleDriveRemoteReadiness.Ready && !allowConsent) {
            _state.update { it.copy(googleDrive = GoogleDriveUiState(remoteReadiness = readiness, message = readiness.userMessage())) }
            return
        }
        _state.update { current ->
            current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Connecting, pendingConsent = null, message = "Checking Google Drive authorization…"))
        }
        manager.authorize { outcome -> applyGoogleDriveOutcome(outcome, allowConsent) }
    }

    private fun completeGoogleDriveAuthorization(data: Intent?) {
        val manager = googleDriveAuthorizationManager ?: return
        _state.update { current -> current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Connecting, pendingConsent = null)) }
        manager.completeAuthorization(data) { outcome -> applyGoogleDriveOutcome(outcome, allowConsent = false) }
    }

    private fun disconnectGoogleDrive() {
        val manager = googleDriveAuthorizationManager ?: return
        _state.update { current -> current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Disconnecting, pendingConsent = null, message = "Revoking Google Drive access…")) }
        manager.revoke { result ->
            result.onSuccess {
                _state.update { it.copy(googleDrive = GoogleDriveUiState(message = "Google Drive disconnected and BKX access revoked.")) }
                refreshBackend()
                refreshArchives()
            }.onFailure { error ->
                _state.update { current -> current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Error, message = error.message ?: "Could not revoke Google Drive access.")) }
            }
        }
    }

    private fun applyGoogleDriveOutcome(outcome: GoogleDriveAuthorizationOutcome, allowConsent: Boolean) {
        when (outcome) {
            GoogleDriveAuthorizationOutcome.Connected -> {
                _state.update { current ->
                    current.copy(googleDrive = GoogleDriveUiState(status = GoogleDriveConnectionStatus.Connected, message = "Google Drive is ready for BKX backup and restore.", lastAuthorizedAtEpochMillis = System.currentTimeMillis(), remoteReadiness = GoogleDriveRemoteReadiness.Ready))
                }
                refreshBackend()
            }
            is GoogleDriveAuthorizationOutcome.NeedsConsent -> {
                _state.update { current ->
                    current.copy(googleDrive = current.googleDrive.copy(
                        status = GoogleDriveConnectionStatus.NeedsConsent,
                        pendingConsent = outcome.pendingIntent.takeIf { allowConsent },
                        message = if (allowConsent) "Google Drive needs your approval." else "Google Drive needs to be reconnected before cloud operations can continue.",
                    ))
                }
            }
            is GoogleDriveAuthorizationOutcome.Failed -> _state.update { current ->
                val readiness = googleDriveAuthorizationManager?.managedRemoteReadiness() ?: current.googleDrive.remoteReadiness
                current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Error, pendingConsent = null, message = outcome.message, remoteReadiness = readiness))
            }
        }
    }

    private fun authorizeGoogleDriveForOperation(stillActive: () -> Boolean, showConnecting: Boolean,
        onReady: (Boolean) -> Unit): () -> Unit {
        val manager = googleDriveAuthorizationManager ?: run { if (stillActive()) onReady(true); return {} }
        if (!stillActive()) return {}
        if (showConnecting) _state.update { current -> current.copy(googleDrive = current.googleDrive.copy(status = GoogleDriveConnectionStatus.Connecting, pendingConsent = null, message = "Refreshing Google Drive access…")) }
        return manager.authorize(showConnecting = showConnecting) { outcome ->
            // An obsolete listing must not launch consent, mutate its draft or
            // dispatch work. Other waiters still receive the shared auth result.
            if (!stillActive()) return@authorize
            when (outcome) {
                GoogleDriveAuthorizationOutcome.Connected -> {
                    applyGoogleDriveOutcome(outcome, allowConsent = false)
                    onReady(true)
                }
                is GoogleDriveAuthorizationOutcome.NeedsConsent -> {
                    applyGoogleDriveOutcome(outcome, allowConsent = true)
                    _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), "Reconnect Google Drive to continue.")) }
                    onReady(false)
                }
                is GoogleDriveAuthorizationOutcome.Failed -> {
                    applyGoogleDriveOutcome(outcome, allowConsent = false)
                    _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), outcome.message)) }
                    onReady(false)
                }
            }
        }
    }

    private fun requestUsesManagedGoogleDrive(request: BridgeRequestEnvelope): Boolean {
        return GoogleDriveRcloneConfig.containsManagedRemoteReference(request.payload.toString())
    }

    private fun refreshSavedJobs() {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(status = ScreenStatus.Loading)) }
        val request = savedJobRequestBuilder.list(nextRequestId("jobs-list"))
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current ->
                    current.copy(savedJobs = current.savedJobs.copy(status = ScreenStatus.Error(failure.title, failure.message), actionInProgress = null))
                }
            },
        ) { result ->
            val jobs = SavedJobBridgeCodec.decodeArtifacts(result.artifacts)
            _state.update { current ->
                current.copy(
                    savedJobs = current.savedJobs.copy(
                        status = if (jobs.isEmpty()) ScreenStatus.Empty("No saved jobs yet. Create one to replay a backup or transfer without rebuilding its options.") else ScreenStatus.Content,
                        items = jobs,
                        actionInProgress = null,
                    ),
                )
            }
        }
    }

    private fun createSavedJob(draft: SavedJobDraft) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(actionInProgress = "create:${draft.jobId}")) }
        executeRequest(
            request = savedJobRequestBuilder.create(nextRequestId("job-create"), draft),
            recordInHistory = false,
            onFailure = { failure -> jobActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(lastActionMessage = result.summary, actionInProgress = null)) }
            refreshSavedJobs()
        }
    }

    private fun updateSavedJob(jobId: String, expectedRevision: Long, draft: SavedJobDraft) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(actionInProgress = "update:$jobId")) }
        executeRequest(
            request = savedJobRequestBuilder.update(nextRequestId("job-update"), jobId, expectedRevision, draft),
            recordInHistory = false,
            onFailure = { failure -> jobActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(lastActionMessage = result.summary, actionInProgress = null)) }
            refreshSavedJobs()
        }
    }

    private fun cloneSavedJob(sourceJobId: String, targetJobId: String, name: String) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(actionInProgress = "clone:$sourceJobId")) }
        executeRequest(
            request = savedJobRequestBuilder.clone(nextRequestId("job-clone"), sourceJobId, targetJobId, name),
            recordInHistory = false,
            onFailure = { failure -> jobActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(lastActionMessage = result.summary, actionInProgress = null)) }
            refreshSavedJobs()
        }
    }

    private fun deleteSavedJob(jobId: String) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(actionInProgress = "delete:$jobId")) }
        executeRequest(
            request = savedJobRequestBuilder.delete(nextRequestId("job-delete"), jobId),
            recordInHistory = false,
            onFailure = { failure -> jobActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(lastActionMessage = result.summary, actionInProgress = null)) }
            refreshSavedJobs()
        }
    }

    private fun executeSavedJob(jobId: String, plan: Boolean) {
        val job = _state.value.savedJobs.items.firstOrNull { it.jobId == jobId } ?: return
        _state.update { current ->
            current.copy(savedJobs = current.savedJobs.copy(actionInProgress = if (plan) "plan:$jobId" else "run:$jobId"))
        }
        val backendHint = job.operation.repositoryRef?.let { repositoryId ->
            _state.value.repositories.items.firstOrNull { it.repositoryId == repositoryId }?.backend
        }
        val effectiveOperation = OperationClassifier.effectiveOperation(job.operation.operation)
        val request = if (plan) {
            savedJobRequestBuilder.plan(nextRequestId("job-plan"), jobId, backendHint)
        } else {
            savedJobRequestBuilder.run(nextRequestId("job-run"), jobId, backendHint, effectiveOperation)
        }
        executeRequest(
            request = request,
            recordInHistory = !plan,
            feedbackDestination = BkxDestination.Backup,
            onFailure = { failure -> jobActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(lastActionMessage = result.summary, actionInProgress = null)) }
            if (!plan) refreshRuns()
        }
    }

    private fun replayRun(runId: String, jobId: String?) {
        val effectiveOperation = _state.value.recentRuns.firstOrNull { it.requestId == runId }?.operation
            ?.let { OperationClassifier.effectiveOperation(it) }
        val request = savedJobRequestBuilder.replay(nextRequestId("run-replay"), runId, jobId, effectiveOperation)
        executeRequest(
            request = request,
            recordInHistory = true,
            feedbackDestination = BkxDestination.Backup,
            onFailure = { failure ->
                _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), failure.message)) }
            },
        ) { result ->
            _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), result.summary)) }
            refreshRuns()
        }
    }

    private fun jobActionFailure(failure: OperationFailureUiState) {
        _state.update { current ->
            current.copy(
                savedJobs = current.savedJobs.copy(actionInProgress = null, lastActionMessage = failure.message),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), failure.message),
            )
        }
    }

    private fun refreshSavedJobSchedules() {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleStatus = ScreenStatus.Loading)) }
        executeRequest(
            request = savedJobScheduleRequestBuilder.list(nextRequestId("schedules-list")),
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleStatus = ScreenStatus.Error(failure.title, failure.message), scheduleActionInProgress = null)) }
            },
        ) { result ->
            val schedules = SavedJobScheduleBridgeCodec.decodeArtifacts(result.artifacts)
            _state.update { current ->
                current.copy(savedJobs = current.savedJobs.copy(
                    scheduleStatus = if (schedules.isEmpty()) ScreenStatus.Empty("No recurring saved-job schedules yet.") else ScreenStatus.Content,
                    schedules = schedules,
                    scheduleActionInProgress = null,
                ))
            }
        }
    }

    private fun putSavedJobSchedule(schedule: SavedJobScheduleDefinition) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleActionInProgress = "put:${schedule.scheduleId}")) }
        executeRequest(
            request = savedJobScheduleRequestBuilder.put(nextRequestId("schedule-put"), schedule),
            recordInHistory = false,
            onFailure = { failure -> scheduleActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleMessage = result.summary, scheduleActionInProgress = null)) }
            refreshSavedJobSchedules()
        }
    }

    private fun setSavedJobScheduleEnabled(scheduleId: String, enabled: Boolean) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleActionInProgress = "toggle:$scheduleId")) }
        executeRequest(
            request = savedJobScheduleRequestBuilder.setEnabled(nextRequestId("schedule-toggle"), scheduleId, enabled),
            recordInHistory = false,
            onFailure = { failure -> scheduleActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleMessage = result.summary, scheduleActionInProgress = null)) }
            refreshSavedJobSchedules()
        }
    }

    private fun deleteSavedJobSchedule(scheduleId: String) {
        _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleActionInProgress = "delete:$scheduleId")) }
        executeRequest(
            request = savedJobScheduleRequestBuilder.delete(nextRequestId("schedule-delete"), scheduleId),
            recordInHistory = false,
            onFailure = { failure -> scheduleActionFailure(failure) },
        ) { result ->
            _state.update { current -> current.copy(savedJobs = current.savedJobs.copy(scheduleMessage = result.summary, scheduleActionInProgress = null)) }
            refreshSavedJobSchedules()
        }
    }

    private fun scheduleActionFailure(failure: OperationFailureUiState) {
        _state.update { current ->
            current.copy(
                savedJobs = current.savedJobs.copy(scheduleActionInProgress = null, scheduleMessage = failure.message),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), failure.message),
            )
        }
    }

    private fun refreshRepositories() {
        _state.update { current -> current.copy(repositories = current.repositories.copy(status = ScreenStatus.Loading)) }
        executeRequest(
            request = repositoryRequestBuilder.list(nextRequestId("repositories-list")),
            recordInHistory = false,
            onFailure = { failure ->
                _state.update { current -> current.copy(repositories = current.repositories.copy(status = ScreenStatus.Error(failure.title, failure.message), actionInProgress = null)) }
            },
        ) { result ->
            val repositories = RepositoryBridgeCodec.decodeArtifacts(result.artifacts)
            _state.update { current ->
                current.copy(
                    repositories = current.repositories.copy(
                        status = if (repositories.isEmpty()) ScreenStatus.Empty("No incremental repositories yet. Add a local, rclone, or BKX-managed Google Drive repository.") else ScreenStatus.Content,
                        items = repositories,
                        actionInProgress = null,
                    ),
                )
            }
        }
    }

    private fun addRepository(spec: RepositoryCreateSpec) {
        _state.update { current -> current.copy(repositories = current.repositories.copy(actionInProgress = "add:${spec.repositoryId}")) }
        executeRequest(
            request = repositoryRequestBuilder.add(nextRequestId("repository-add"), spec),
            recordInHistory = false,
            onFailure = { failure -> repositoryActionFailure(spec.repositoryId, failure) },
        ) { result ->
            repositoryActionSuccess(spec.repositoryId, result.summary)
            refreshRepositories()
        }
    }

    private fun initializeRepository(repositoryId: String) = withRepository(repositoryId) { repository ->
        repositoryOperation(repository, "init", repositoryRequestBuilder.initialize(nextRequestId("repository-init"), repository), recordInHistory = true)
    }

    private fun checkRepository(repositoryId: String) = withRepository(repositoryId) { repository ->
        repositoryOperation(repository, "check", repositoryRequestBuilder.check(nextRequestId("repository-check"), repository), recordInHistory = true)
    }

    private fun pruneRepository(repositoryId: String, dryRun: Boolean) = withRepository(repositoryId) { repository ->
        repositoryOperation(
            repository,
            if (dryRun) "prune-preview" else "prune",
            repositoryRequestBuilder.prune(nextRequestId(if (dryRun) "repository-prune-preview" else "repository-prune"), repository, dryRun = dryRun, confirm = !dryRun),
            recordInHistory = !dryRun,
        )
    }

    private fun setRepositoryRetention(repositoryId: String, policy: RetentionPolicy) {
        val request = repositoryRequestBuilder.retentionSet(nextRequestId("retention-set"), repositoryId, policy)
        _state.update { current -> current.copy(repositories = current.repositories.copy(actionInProgress = "retention-set:$repositoryId")) }
        executeRequest(request, recordInHistory = false, onFailure = { failure -> repositoryActionFailure(repositoryId, failure) }) { result ->
            repositoryActionSuccess(repositoryId, result.summary)
            refreshRepositories()
        }
    }

    private fun applyRetention(repositoryId: String, dryRun: Boolean) = withRepository(repositoryId) { repository ->
        repositoryOperation(
            repository,
            if (dryRun) "retention-preview" else "retention-apply",
            repositoryRequestBuilder.retentionApply(nextRequestId(if (dryRun) "retention-preview" else "retention-apply"), repository, dryRun = dryRun, confirm = !dryRun),
            recordInHistory = !dryRun,
        )
    }

    private fun removeRepository(repositoryId: String) {
        _state.update { current -> current.copy(repositories = current.repositories.copy(actionInProgress = "remove:$repositoryId")) }
        executeRequest(
            request = repositoryRequestBuilder.remove(nextRequestId("repository-remove"), repositoryId),
            recordInHistory = false,
            onFailure = { failure -> repositoryActionFailure(repositoryId, failure) },
        ) { result ->
            repositoryActionSuccess(repositoryId, result.summary)
            refreshRepositories()
        }
    }

    private fun withRepository(repositoryId: String, block: (RepositoryDefinition) -> Unit) {
        val repository = _state.value.repositories.items.firstOrNull { it.repositoryId == repositoryId }
        if (repository == null) {
            _state.update { current -> current.copy(uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), "Repository $repositoryId is no longer available.")) }
            refreshRepositories()
            return
        }
        block(repository)
    }

    private fun repositoryOperation(repository: RepositoryDefinition, action: String, request: BridgeRequestEnvelope, recordInHistory: Boolean) {
        val key = "$action:${repository.repositoryId}"
        _state.update { current -> current.copy(repositories = current.repositories.copy(actionInProgress = key)) }
        executeRequest(
            request = request,
            recordInHistory = recordInHistory,
            feedbackDestination = BkxDestination.Backup,
            onFailure = { failure -> repositoryActionFailure(repository.repositoryId, failure) },
        ) { result ->
            repositoryActionSuccess(repository.repositoryId, result.summary)
            refreshRepositories()
        }
    }

    private fun repositoryActionSuccess(repositoryId: String, message: String) {
        _state.update { current ->
            current.copy(
                repositories = current.repositories.copy(
                    actionInProgress = null,
                    messages = current.repositories.messages + (repositoryId to message),
                ),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), message),
            )
        }
    }

    private fun repositoryActionFailure(repositoryId: String, failure: OperationFailureUiState) {
        _state.update { current ->
            current.copy(
                repositories = current.repositories.copy(
                    actionInProgress = null,
                    messages = current.repositories.messages + (repositoryId to failure.message),
                ),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), failure.message),
            )
        }
    }

    private fun ensureSnapshotRepositoryAndRefresh() {
        val currentId = _state.value.snapshots.repositoryId
        val available = _state.value.repositories.items
        val selected = available.firstOrNull { it.repositoryId == currentId } ?: available.firstOrNull()
        if (selected == null) {
            _state.update { current ->
                current.copy(
                    snapshots = current.snapshots.copy(
                        status = ScreenStatus.Empty("Add or connect a Restic repository before browsing snapshots."),
                        repositoryId = null,
                        items = emptyList(),
                        selectedSnapshot = null,
                        entries = emptyList(),
                    ),
                )
            }
            return
        }
        if (currentId != selected.repositoryId) {
            _state.update { current -> current.copy(snapshots = SnapshotsUiState(repositoryId = selected.repositoryId)) }
        }
        refreshSnapshots()
    }

    private fun selectSnapshotRepository(repositoryId: String) {
        if (_state.value.repositories.items.none { it.repositoryId == repositoryId }) return
        navigate { current -> current.copy(selectedDestination = BkxDestination.Backup, backupRoute = BackupRoute.Snapshots, snapshots = SnapshotsUiState(repositoryId = repositoryId)) }
        refreshSnapshots()
    }

    private fun refreshSnapshots() {
        val repositoryId = _state.value.snapshots.repositoryId ?: run {
            ensureSnapshotRepositoryAndRefresh()
            return
        }
        withRepository(repositoryId) { repository ->
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(status = ScreenStatus.Loading, actionInProgress = "list:$repositoryId", message = null)) }
            val request = repositoryRequestBuilder.snapshots(nextRequestId("snapshots-list"), repository)
            bindResponse(request, BkxBoundEntityKind.SnapshotRepository, repository.repositoryId)
            executeRequest(
                request = request,
                recordInHistory = false,
                onFailure = { failure -> snapshotActionFailure(failure, listFailure = true) },
            ) { result ->
                if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.SnapshotRepository, repository.repositoryId, _state.value.snapshots.repositoryId)) return@executeRequest
                val snapshots = SnapshotBridgeCodec.decodeSnapshots(result.artifacts)
                val selectedId = _state.value.snapshots.selectedSnapshot?.id
                val selected = snapshots.firstOrNull { it.id == selectedId }
                _state.update { current ->
                    current.copy(
                        snapshots = current.snapshots.copy(
                            status = if (snapshots.isEmpty()) ScreenStatus.Empty("No snapshots in this repository yet. Run an incremental backup to create one.") else ScreenStatus.Content,
                            items = snapshots,
                            selectedSnapshot = selected,
                            actionInProgress = null,
                            message = result.summary,
                        ),
                    )
                }
            }
        }
    }

    private fun selectSnapshot(snapshot: SnapshotDescriptor) {
        val shortId = snapshot.shortId.ifBlank { snapshot.id.take(8) }
        navigate { current ->
            current.copy(
                selectedDestination = BkxDestination.Backup,
                backupRoute = BackupRoute.Snapshots,
                snapshots = current.snapshots.copy(
                    selectedSnapshot = snapshot,
                    browseStatus = ScreenStatus.Loading,
                    browsePath = "/",
                    entries = emptyList(),
                    selectedRestorePaths = emptySet(),
                    restoreTarget = "/storage/emulated/0/BKX/Restores/$shortId",
                    restorePreview = null,
                    restoreResult = null,
                    diff = null,
                    compareTargetId = null,
                    message = null,
                ),
            )
        }
        browseSnapshotPath("/")
    }

    private fun browseSnapshotPath(path: String) {
        val snapshotState = _state.value.snapshots
        val repositoryId = snapshotState.repositoryId ?: return
        val snapshot = snapshotState.selectedSnapshot ?: return
        val normalized = path.trim().ifBlank { "/" }
        if (!normalized.startsWith("/")) return
        withRepository(repositoryId) { repository ->
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(browseStatus = ScreenStatus.Loading, browsePath = normalized, entries = emptyList(), actionInProgress = "browse:${snapshot.id}")) }
            val request = repositoryRequestBuilder.snapshotBrowse(nextRequestId("snapshot-browse"), repository, snapshot.id, normalized)
            bindResponse(request, BkxBoundEntityKind.SnapshotBrowsePath, "$repositoryId:${snapshot.id}:$normalized")
            executeRequest(
                request = request,
                recordInHistory = false,
                onFailure = { failure ->
                    _state.update { current -> current.copy(snapshots = current.snapshots.copy(browseStatus = ScreenStatus.Error(failure.title, failure.message), actionInProgress = null, message = failure.message)) }
                },
            ) { result ->
                if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.SnapshotBrowsePath, "$repositoryId:${snapshot.id}:$normalized", currentSnapshotBrowseEntityId())) return@executeRequest
                val entries = SnapshotBridgeCodec.decodeNodes(result.artifacts)
                _state.update { current ->
                    current.copy(
                        snapshots = current.snapshots.copy(
                            browseStatus = if (entries.isEmpty()) ScreenStatus.Empty("This folder is empty in the selected snapshot.") else ScreenStatus.Content,
                            browsePath = normalized,
                            entries = entries,
                            actionInProgress = null,
                            message = result.summary,
                        ),
                    )
                }
            }
        }
    }

    private fun toggleSnapshotRestorePath(path: String) {
        val normalized = path.trim()
        if (!normalized.startsWith("/")) return
        _state.update { current ->
            val selected = current.snapshots.selectedRestorePaths.toMutableSet()
            if (!selected.add(normalized)) selected.remove(normalized)
            current.copy(snapshots = current.snapshots.copy(selectedRestorePaths = selected, restorePreview = null, restoreResult = null))
        }
    }

    private fun setSnapshotRestoreTarget(path: String) {
        val normalized = path.trim().replace(Regex("/+"), "/").let { if (it.length > 1) it.trimEnd('/') else it }
        val issue = when {
            !normalized.startsWith("/") -> "Restore target must be an absolute device path."
            else -> RestoreDestinationPolicy.blockedReason(normalized)
        }
        if (issue != null) {
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(message = issue, restorePreview = null)) }
            return
        }
        _state.update { current -> current.copy(snapshots = current.snapshots.copy(restoreTarget = normalized, restorePreview = null, restoreResult = null, message = null)) }
    }

    private fun compareSnapshotWithPrevious() {
        val snapshotState = _state.value.snapshots
        val currentSnapshot = snapshotState.selectedSnapshot ?: return
        val repositoryId = snapshotState.repositoryId ?: return
        val index = snapshotState.items.indexOfFirst { it.id == currentSnapshot.id }
        val previous = snapshotState.items.getOrNull(index + 1)
        if (index < 0 || previous == null) {
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(message = "There is no older snapshot to compare with this one.")) }
            return
        }
        withRepository(repositoryId) { repository ->
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(actionInProgress = "diff:${currentSnapshot.id}", diff = null, compareTargetId = previous.id)) }
            val request = repositoryRequestBuilder.snapshotDiff(nextRequestId("snapshot-diff"), repository, previous.id, currentSnapshot.id, metadata = true)
            bindResponse(request, BkxBoundEntityKind.Snapshot, "$repositoryId:${currentSnapshot.id}:${previous.id}")
            executeRequest(
                request = request,
                recordInHistory = false,
                onFailure = { failure -> snapshotActionFailure(failure) },
            ) { result ->
                if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Snapshot, "$repositoryId:${currentSnapshot.id}:${previous.id}", currentSnapshotDiffEntityId())) return@executeRequest
                _state.update { current -> current.copy(snapshots = current.snapshots.copy(actionInProgress = null, diff = SnapshotBridgeCodec.decodeDiff(result.artifacts), message = result.summary)) }
            }
        }
    }

    private fun runSnapshotRestore(dryRun: Boolean) {
        val snapshotState = _state.value.snapshots
        val repositoryId = snapshotState.repositoryId ?: return
        val snapshot = snapshotState.selectedSnapshot ?: return
        val target = snapshotState.restoreTarget.trim()
        val issue = when {
            !target.startsWith("/") -> "Restore target must be an absolute device path."
            else -> RestoreDestinationPolicy.blockedReason(target)
        }
        if (issue != null) {
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(message = issue)) }
            return
        }
        withRepository(repositoryId) { repository ->
            val request = repositoryRequestBuilder.snapshotRestore(
                requestId = nextRequestId(if (dryRun) "snapshot-restore-preview" else "snapshot-restore"),
                repository = repository,
                snapshot = snapshot.id,
                target = target,
                includes = snapshotState.restoreIncludes,
                overwrite = snapshotState.overwriteMode,
                dryRun = dryRun,
            )
            val restoreEntityId = "$repositoryId:${snapshot.id}:$target:${snapshotState.restoreIncludes.joinToString("|")}:$dryRun"
            bindResponse(request, BkxBoundEntityKind.Snapshot, restoreEntityId)
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(actionInProgress = if (dryRun) "restore-preview:${snapshot.id}" else "restore:${snapshot.id}", message = null)) }
            executeRequest(
                request = request,
                recordInHistory = !dryRun,
                feedbackDestination = if (dryRun) null else BkxDestination.Backup,
                onFailure = { failure -> snapshotActionFailure(failure) },
            ) { result ->
                if (!acceptActiveBinding(result.requestId, BkxBoundEntityKind.Snapshot, restoreEntityId, currentSnapshotRestoreEntityId(dryRun))) return@executeRequest
                val decoded = SnapshotBridgeCodec.decodeRestoreResult(result.artifacts)
                _state.update { current ->
                    current.copy(
                        snapshots = current.snapshots.copy(
                            actionInProgress = null,
                            restorePreview = if (dryRun) decoded else current.snapshots.restorePreview,
                            restoreResult = if (dryRun) current.snapshots.restoreResult else decoded,
                            message = result.summary,
                        ),
                    )
                }
                if (!dryRun) refreshRuns()
            }
        }
    }

    private fun forgetSnapshot(snapshotId: String) {
        val repositoryId = _state.value.snapshots.repositoryId ?: return
        withRepository(repositoryId) { repository ->
            _state.update { current -> current.copy(snapshots = current.snapshots.copy(actionInProgress = "forget:$snapshotId")) }
            executeRequest(
                request = repositoryRequestBuilder.snapshotForget(nextRequestId("snapshot-forget"), repository, snapshotId, confirm = true),
                recordInHistory = true,
                feedbackDestination = BkxDestination.Backup,
                onFailure = { failure -> snapshotActionFailure(failure) },
            ) { result ->
                _state.update { current ->
                    val clearSelected = current.snapshots.selectedSnapshot?.id == snapshotId
                    current.copy(
                        snapshots = current.snapshots.copy(
                            actionInProgress = null,
                            selectedSnapshot = if (clearSelected) null else current.snapshots.selectedSnapshot,
                            entries = if (clearSelected) emptyList() else current.snapshots.entries,
                            selectedRestorePaths = if (clearSelected) emptySet() else current.snapshots.selectedRestorePaths,
                            message = result.summary,
                        ),
                    )
                }
                refreshSnapshots()
            }
        }
    }

    private fun snapshotActionFailure(failure: OperationFailureUiState, listFailure: Boolean = false) {
        _state.update { current ->
            current.copy(
                snapshots = current.snapshots.copy(
                    status = if (listFailure) ScreenStatus.Error(failure.title, failure.message) else current.snapshots.status,
                    actionInProgress = null,
                    message = failure.message,
                ),
                uiMessage = BkxUiMessage(messageSequence.incrementAndGet(), failure.message),
            )
        }
    }


    private fun hydrateDestination(destination: BkxDestination) {
        when (destination) {
            BkxDestination.Home -> Unit
            BkxDestination.Backup -> hydrateBackupRoute(_state.value.backupRoute)
            BkxDestination.Archives -> refreshArchives()
            BkxDestination.Activity -> refreshRuns()
            BkxDestination.More -> hydrateMoreRoute(_state.value.moreRoute)
        }
    }

    private fun hydrateBackupRoute(route: BackupRoute) {
        when (route) {
            BackupRoute.Overview -> Unit
            BackupRoute.ImportChroot -> Unit
            BackupRoute.Jobs -> {
                refreshSavedJobs()
                refreshSavedJobSchedules()
            }
            BackupRoute.Snapshots -> ensureSnapshotRepositoryAndRefresh()
            BackupRoute.Repositories -> refreshRepositories()
            BackupRoute.History -> refreshRuns()
        }
    }

    private fun hydrateMoreRoute(route: MoreRoute) {
        when (route) {
            MoreRoute.GoogleDrive -> refreshGoogleDriveAuthorization(allowConsent = false)
            MoreRoute.Remotes -> refreshRepositories()
            MoreRoute.Transfer -> refreshRepositories()
            MoreRoute.Automation -> refreshSavedJobs()
            MoreRoute.Overview, MoreRoute.Diagnostics -> Unit
        }
    }

    private fun revalidateCapabilitiesAfterResume() {
        refreshSettings()
        refreshBackend()
    }

    private fun refreshBackend() {
        invalidateFilesystemListing()
        val generation = readinessSequence.incrementAndGet()
        viewModelScope.launch {
            storageCatalogSequence.incrementAndGet()
            _state.update { it.copy(
                isRefreshing = true, readiness = BackendReadiness.Checking,
                filesystemBrowser = it.filesystemBrowser.copy(listedPath = null, volumeVerificationPending = false, catalogRefreshing = it.filesystemBrowser.open),
            ) }
            val readiness = checkBackendReadiness()
            if (generation != readinessSequence.get()) return@launch
            _state.update { current ->
                current.copy(
                    isRefreshing = false,
                    readiness = readiness,
                )
            }
            val browser = _state.value.filesystemBrowser
            if (browser.open) {
                val removablePath = RemovableVolumePolicy.isObservedVolumePath(browser.currentPath)
                refreshStorageCatalog(reloadCurrent = removablePath)
                if (browser.currentPath.isNotBlank() && !removablePath) loadFilesystem(browser.currentPath)
            }
        }
    }

    private fun refreshRuns() {
        val request = RunHistoryRequestBuilder.list(nextRequestId("runs-list"), limit = 50)
        executeRequest(
            request = request,
            recordInHistory = false,
            onFailure = { publishCachedRuns() },
        ) { result ->
            val sharedRuns = RunHistoryBridgeCodec.decodeArtifacts(result.artifacts)
            viewModelScope.launch {
                sharedRuns.forEach { runSummaryStore.upsert(it) }
                val cached = runSummaryStore.recentRuns(limit = 50)
                val sharedById = sharedRuns.associateBy { it.requestId }
                val merged = (cached.filterNot { it.requestId in sharedById } + sharedRuns)
                    .sortedByDescending { it.startedAtEpochMillis }
                    .take(20)
                publishRuns(merged)
            }
        }
    }

    private fun publishCachedRuns() {
        viewModelScope.launch { publishRuns(runSummaryStore.recentRuns(limit = 20)) }
    }

    private fun publishRuns(runs: List<RunSummary>) {
        _state.update { current ->
            current.copy(recentRuns = runs)
        }
    }

    private fun refreshOperations() {
        viewModelScope.launch {
            val runtime = operationCoordinator.snapshot()
            _state.update { current ->
                val focusedRequestId = current.operationRuntime.focusedRequestId
                current.copy(
                    operationRuntime = if (focusedRequestId == null) runtime else runtime.copy(focusedRequestId = focusedRequestId),
                )
            }
        }
    }

    private fun updateSettings(settings: BkxSettings) {
        _state.update { it.copy(settings = settings) }
        viewModelScope.launch { settingsStore.update(settings) }
    }

    private fun updateOperationRuntimeAndSelectActivity(transform: (OperationRuntimeState) -> OperationRuntimeState) {
        var nextRuntime: OperationRuntimeState? = null
        _state.update { current ->
            val next = transform(current.operationRuntime)
            nextRuntime = next
            current.copy(selectedDestination = BkxDestination.Activity, operationRuntime = next)
        }
        nextRuntime?.let { runtime -> viewModelScope.launch { operationStateStore.update(runtime) } }
    }

    private fun updateOperationRuntime(transform: (OperationRuntimeState) -> OperationRuntimeState) {
        var nextRuntime: OperationRuntimeState? = null
        _state.update { current ->
            val next = transform(current.operationRuntime)
            nextRuntime = next
            current.copy(operationRuntime = next)
        }
        nextRuntime?.let { runtime -> viewModelScope.launch { operationStateStore.update(runtime) } }
    }

    private fun refreshSettings() {
        viewModelScope.launch {
            val settings = settingsStore.read()
            _state.update { it.copy(settings = settings) }
        }
    }

    private fun nextRequestId(prefix: String): String {
        val sequence = requestSequence.incrementAndGet()
        return "$prefix-${System.currentTimeMillis()}-$sequence"
    }

    private fun filesystemDisplayName(path: String): String {
        if (path.startsWith("rclone://", ignoreCase = true)) {
            val uri = path.toUri()
            return uri.lastPathSegment?.takeIf { it.isNotBlank() }
                ?: uri.host?.takeIf { it.isNotBlank() }
                ?: "Remote"
        }
        return path.substringAfterLast('/').ifBlank { path }
    }

    private fun archiveLocation(path: String): ArchiveLocation = ArchiveLocation(
        archiveId = "archive-${path.hashCode().toUInt().toString(16)}",
        displayName = filesystemDisplayName(path).ifBlank { "Archive" },
        stagedPath = path,
    )
}

class BkxAppViewModelFactory(
    private val backendPort: BackendPort,
    private val operationCoordinator: BkxOperationCoordinator,
    private val runSummaryStore: RunSummaryStore,
    private val operationStateStore: OperationStateStore,
    private val settingsStore: SettingsStore,
    private val providerStagingPort: ProviderStagingPort? = null,
    private val providerDestinationPort: ProviderDestinationPort? = null,
    private val googleDriveAuthorizationManager: GoogleDriveAuthorizationManager? = null,
    private val archiveRootsProvider: (Boolean) -> List<String> = { emptyList() },
    private val requestBaseDirectoryPath: String = defaultRequestBaseDirectory(),
    private val applicationRuntime: BkxApplicationRuntime? = null,
    private val chrootctlReadinessPort: ChrootctlReadinessPort? = null,
    private val chrootctlBridgePort: ChrootctlBridgePort? = null,
    private val chrootctlExportCoordinator: ChrootctlExportCoordinator? = null,
    private val chrootctlImportCoordinator: ChrootctlImportCoordinator? = null,
    private val storageCatalogProvider: suspend (BackendReadiness) -> List<StorageCatalogEntry> = { emptyList() },
    private val storageLibraryStore: StorageLibraryStore? = null,
    private val pickerPreferenceStore: com.mikeyphw.bkx.android.core.files.PickerPreferenceStore? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BkxAppViewModel::class.java)) {
            return BkxAppViewModel(
                backendPort = backendPort,
                runSummaryStore = runSummaryStore,
                operationStateStore = operationStateStore,
                settingsStore = settingsStore,
                providerStagingPort = providerStagingPort,
                providerDestinationPort = providerDestinationPort,
                googleDriveAuthorizationManager = googleDriveAuthorizationManager,
                archiveRootsProvider = archiveRootsProvider,
                requestBaseDirectoryPath = requestBaseDirectoryPath,
                applicationRuntime = applicationRuntime,
                chrootctlReadinessPort = chrootctlReadinessPort,
                chrootctlBridgePort = chrootctlBridgePort,
                chrootctlExportCoordinator = chrootctlExportCoordinator,
                chrootctlImportCoordinator = chrootctlImportCoordinator,
                operationCoordinator = operationCoordinator,
                storageCatalogProvider = storageCatalogProvider,
                storageLibraryStore = storageLibraryStore,
                pickerPreferenceStore = pickerPreferenceStore,
            ) as T
        }
        throw IllegalArgumentException("Unsupported ViewModel class: ${modelClass.name}")
    }
}


private fun defaultRequestBaseDirectory(): String =
    File(System.getProperty("java.io.tmpdir") ?: "/tmp", "bkx-android-requests").absolutePath
