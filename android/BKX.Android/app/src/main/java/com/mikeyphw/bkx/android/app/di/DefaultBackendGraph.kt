package com.mikeyphw.bkx.android.app.di

import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.files.StorageCatalogEntry
import com.mikeyphw.bkx.android.core.files.PrivilegedMountObservation
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import kotlinx.coroutines.CancellationException
import java.util.UUID
import com.mikeyphw.bkx.android.core.remotes.RcloneConfigManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import android.content.Context
import com.mikeyphw.bkx.android.app.chrootctl.ChrootctlExportCoordinator
import com.mikeyphw.bkx.android.app.chrootctl.ChrootctlImportCoordinator
import com.mikeyphw.bkx.android.app.runtime.BkxApplicationRuntime
import com.mikeyphw.bkx.android.app.runtime.BkxOperationCoordinator
import com.mikeyphw.bkx.android.automation.BkxAutomationEngine
import com.mikeyphw.bkx.android.automation.ChrootctlSavedJobExecutor
import com.mikeyphw.bkx.android.automation.BkxTaskerConditionPublisher
import com.mikeyphw.bkx.android.automation.BkxTaskerConditionStore
import com.mikeyphw.bkx.android.automation.SharedPreferencesBkxTaskerConditionStore
import com.mikeyphw.bkx.android.automation.CoordinatorAutomationOperationPort
import com.mikeyphw.bkx.android.automation.GoogleManagedDriveRefreshPort
import com.mikeyphw.bkx.android.automation.SharedPreferencesAutomationStateStore
import com.mikeyphw.bkx.android.app.drive.GoogleDriveAuthorizationManager
import com.mikeyphw.bkx.android.app.store.SharedPreferencesOperationStateStore
import com.mikeyphw.bkx.android.app.store.SharedPreferencesRunSummaryStore
import com.mikeyphw.bkx.android.app.store.SharedPreferencesSettingsStore
import com.mikeyphw.bkx.android.app.store.SharedPreferencesSavedJobStore
import com.mikeyphw.bkx.android.core.backend.BackendPort
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlBridgePort
import com.mikeyphw.bkx.android.core.chrootctl.ChrootctlReadinessPort
import com.mikeyphw.bkx.android.core.files.ProviderDestinationPort
import com.mikeyphw.bkx.android.core.files.ProviderStagingPort
import com.mikeyphw.bkx.android.core.operations.OperationStateStore
import com.mikeyphw.bkx.android.core.jobs.SavedJobStore
import com.mikeyphw.bkx.android.core.runs.RunSummaryStore
import com.mikeyphw.bkx.android.core.settings.SettingsStore
import com.mikeyphw.bkx.android.core.state.BkxControlPlaneRoot
import com.mikeyphw.bkx.android.core.state.BkxControlPlaneRootResolver
import com.mikeyphw.bkx.android.embedded.EmbeddedBkxBackend
import com.mikeyphw.bkx.android.embedded.GoNativeGateway
import com.mikeyphw.bkx.android.embedded.RootAwareGateway
import com.mikeyphw.bkx.android.files.AndroidProviderDestinationManager
import com.mikeyphw.bkx.android.files.AndroidProviderStagingManager
import com.mikeyphw.bkx.android.root.ChrootctlArtifactHandoff
import com.mikeyphw.bkx.android.root.ChrootctlImportHandoff
import com.mikeyphw.bkx.android.root.RootBkxServiceClient
import com.mikeyphw.bkx.android.root.RootChrootctlBridgePort
import com.mikeyphw.bkx.android.root.ChrootctlOperationLedger
import com.mikeyphw.bkx.android.root.RootChrootctlReadinessPort
import com.mikeyphw.bkx.android.storage.AndroidStorageAccessManager

/** Process-scoped graph: one root client/backend/coordinator per Android process. */
private fun Context.stableApplicationContext(): Context = applicationContext ?: this

object DefaultBackendGraph {
    @Volatile private var backendInstance: BackendPort? = null
    @Volatile private var rootClientInstance: RootBkxServiceClient? = null
    @Volatile private var chrootctlReadinessPortInstance: ChrootctlReadinessPort? = null
    @Volatile private var chrootctlBridgePortInstance: ChrootctlBridgePort? = null
    @Volatile private var chrootctlArtifactHandoffInstance: ChrootctlArtifactHandoff? = null
    @Volatile private var chrootctlExportCoordinatorInstance: ChrootctlExportCoordinator? = null
    @Volatile private var chrootctlImportHandoffInstance: ChrootctlImportHandoff? = null
    @Volatile private var chrootctlImportCoordinatorInstance: ChrootctlImportCoordinator? = null
    @Volatile private var runStoreInstance: RunSummaryStore? = null
    @Volatile private var operationStoreInstance: OperationStateStore? = null
    @Volatile private var settingsStoreInstance: SharedPreferencesSettingsStore? = null
    @Volatile private var savedJobStoreInstance: SavedJobStore? = null
    @Volatile private var coordinatorInstance: BkxOperationCoordinator? = null
    @Volatile private var providerStagingInstance: ProviderStagingPort? = null
    @Volatile private var providerDestinationInstance: ProviderDestinationPort? = null
    @Volatile private var googleDriveManagerInstance: GoogleDriveAuthorizationManager? = null
    @Volatile private var automationEngineInstance: BkxAutomationEngine? = null
    @Volatile private var taskerConditionStoreInstance: BkxTaskerConditionStore? = null
    @Volatile private var taskerConditionPublisherInstance: BkxTaskerConditionPublisher? = null
    @Volatile private var applicationRuntimeInstance: BkxApplicationRuntime? = null


    fun applicationRuntime(context: Context): BkxApplicationRuntime = applicationRuntimeInstance ?: synchronized(this) {
        applicationRuntimeInstance ?: BkxApplicationRuntime(
            context = context.stableApplicationContext(),
            coordinatorProvider = { operationCoordinator(context.stableApplicationContext()) },
        ).also { applicationRuntimeInstance = it }
    }

    fun controlPlaneRoot(context: Context): BkxControlPlaneRoot =
        BkxControlPlaneRootResolver.resolve(context.stableApplicationContext())

    fun backendPort(context: Context): BackendPort = backendInstance ?: synchronized(this) {
        backendInstance ?: run {
            val appContext = context.stableApplicationContext()
            val settings = sharedSettingsStore(appContext)
            val local = GoNativeGateway(appContext, providerStaging = providerStaging(appContext))
            val root = rootClient(appContext)
            EmbeddedBkxBackend(
                gateway = com.mikeyphw.bkx.android.embedded.SavedStorageGateway(
                    delegate = RootAwareGateway(
                        localGateway = local,
                        rootClient = root,
                        modeProvider = { settings.readNow().rootAccessMode },
                    ),
                    staging = providerStaging(appContext),
                    destinationPort = providerDestination(appContext),
                    freshCatalog = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AndroidStorageAccessManager(appContext).discoverEndpointCapabilities(rootAvailable = false) } },
                ),
            ).also { backendInstance = it }
        }
    }


    fun chrootctlReadinessPort(context: Context): ChrootctlReadinessPort = chrootctlReadinessPortInstance ?: synchronized(this) {
        chrootctlReadinessPortInstance ?: run {
            val appContext = context.stableApplicationContext()
            val settings = sharedSettingsStore(appContext)
            RootChrootctlReadinessPort(
                rootClient = rootClient(appContext),
                modeProvider = { settings.readNow().rootAccessMode },
            ).also { chrootctlReadinessPortInstance = it }
        }
    }

    fun chrootctlBridgePort(context: Context): ChrootctlBridgePort = chrootctlBridgePortInstance ?: synchronized(this) {
        chrootctlBridgePortInstance ?: run {
            val appContext = context.stableApplicationContext()
            val settings = sharedSettingsStore(appContext)
            RootChrootctlBridgePort(
                rootClient = rootClient(appContext),
                readinessPort = chrootctlReadinessPort(appContext),
                modeProvider = { settings.readNow().rootAccessMode },
                operationLedger = ChrootctlOperationLedger(appContext),
            ).also { chrootctlBridgePortInstance = it }
        }
    }

    fun chrootctlArtifactHandoff(context: Context): ChrootctlArtifactHandoff = chrootctlArtifactHandoffInstance ?: synchronized(this) {
        chrootctlArtifactHandoffInstance ?: ChrootctlArtifactHandoff(
            context = context.stableApplicationContext(),
            rootClient = rootClient(context.stableApplicationContext()),
        ).also { chrootctlArtifactHandoffInstance = it }
    }

    fun chrootctlExportCoordinator(context: Context): ChrootctlExportCoordinator = chrootctlExportCoordinatorInstance ?: synchronized(this) {
        chrootctlExportCoordinatorInstance ?: ChrootctlExportCoordinator(
            chrootctl = chrootctlBridgePort(context.stableApplicationContext()),
            handoff = chrootctlArtifactHandoff(context.stableApplicationContext()),
            bkxOperations = operationCoordinator(context.stableApplicationContext()),
        ).also { chrootctlExportCoordinatorInstance = it }
    }

    private fun rootClient(context: Context): RootBkxServiceClient = rootClientInstance ?: synchronized(this) {
        rootClientInstance ?: RootBkxServiceClient(context.stableApplicationContext()).also { rootClientInstance = it }
    }

    fun chrootctlImportHandoff(context: Context): ChrootctlImportHandoff = chrootctlImportHandoffInstance ?: synchronized(this) {
        chrootctlImportHandoffInstance ?: ChrootctlImportHandoff(
            context.stableApplicationContext(),
            rootClient(context.stableApplicationContext()),
        ).also { chrootctlImportHandoffInstance = it }
    }

    fun chrootctlImportCoordinator(context: Context): ChrootctlImportCoordinator = chrootctlImportCoordinatorInstance ?: synchronized(this) {
        chrootctlImportCoordinatorInstance ?: ChrootctlImportCoordinator(
            chrootctl = chrootctlBridgePort(context.stableApplicationContext()),
            handoff = chrootctlImportHandoff(context.stableApplicationContext()),
            bkxOperations = operationCoordinator(context.stableApplicationContext()),
        ).also { chrootctlImportCoordinatorInstance = it }
    }

    fun runSummaryStore(context: Context): RunSummaryStore = runStoreInstance ?: synchronized(this) {
        runStoreInstance ?: SharedPreferencesRunSummaryStore(context.stableApplicationContext()).also { runStoreInstance = it }
    }

    fun operationStateStore(context: Context): OperationStateStore = operationStoreInstance ?: synchronized(this) {
        operationStoreInstance ?: SharedPreferencesOperationStateStore(context.stableApplicationContext()).also { operationStoreInstance = it }
    }

    fun settingsStore(context: Context): SettingsStore = sharedSettingsStore(context.stableApplicationContext())

    fun savedJobStore(context: Context): SavedJobStore = savedJobStoreInstance ?: synchronized(this) {
        savedJobStoreInstance ?: SharedPreferencesSavedJobStore(context.stableApplicationContext()).also { savedJobStoreInstance = it }
    }

    fun providerDestination(context: Context): ProviderDestinationPort = providerDestinationInstance ?: synchronized(this) {
        providerDestinationInstance ?: AndroidProviderDestinationManager(context.stableApplicationContext()).also { providerDestinationInstance = it }
    }

    fun providerStaging(context: Context): ProviderStagingPort = providerStagingInstance ?: synchronized(this) {
        providerStagingInstance ?: AndroidProviderStagingManager(context.stableApplicationContext()).also { providerStagingInstance = it }
    }

    fun taskerConditionStore(context: Context): BkxTaskerConditionStore = taskerConditionStoreInstance ?: synchronized(this) {
        taskerConditionStoreInstance ?: SharedPreferencesBkxTaskerConditionStore(context.stableApplicationContext()).also { taskerConditionStoreInstance = it }
    }

    fun taskerConditionPublisher(context: Context): BkxTaskerConditionPublisher = taskerConditionPublisherInstance ?: synchronized(this) {
        taskerConditionPublisherInstance ?: BkxTaskerConditionPublisher(
            context.stableApplicationContext(),
            taskerConditionStore(context),
        ).also { taskerConditionPublisherInstance = it }
    }

    fun googleDriveAuthorizationManager(context: Context): GoogleDriveAuthorizationManager = googleDriveManagerInstance ?: synchronized(this) {
        googleDriveManagerInstance ?: GoogleDriveAuthorizationManager(
            context.stableApplicationContext(),
            taskerConditionPublisher = taskerConditionPublisher(context),
        ).also { googleDriveManagerInstance = it }
    }

    suspend fun storageCatalog(context: Context, readiness: BackendReadiness): List<StorageCatalogEntry> = withContext(Dispatchers.IO) {
        val app = context.stableApplicationContext()
        val ready = readiness as? BackendReadiness.Ready
        val snapshot = runCatching { RcloneConfigManager(app).snapshot() }.getOrNull()
        val settings = sharedSettingsStore(app)
        val rootEnabled = ready?.isRoot == true && settings.readNow().rootAccessMode != RootAccessMode.Disabled
        val publicCatalog = AndroidStorageAccessManager(app).discoverEndpointCapabilities(
            rootAvailable = rootEnabled,
            rcloneSnapshot = snapshot,
            rcloneRuntimeAvailable = ready?.let { "remote.rclone" in it.capabilities },
            rcloneConfigAvailable = ready?.let { "remote.rclone.configured" in it.capabilities },
        )
        val mounts = if (rootEnabled && ready != null && RemovableVolumePolicy.PRIVILEGED_CAPABILITY in ready.capabilities) {
            try {
                val root = rootClient(app)
                if (!root.rootAvailable() || settings.readNow().rootAccessMode == RootAccessMode.Disabled) emptyList()
                else {
                    val request = BridgeRequestEnvelope(requestId = "mounts-${UUID.randomUUID()}", operation = RemovableVolumePolicy.PRIVILEGED_CAPABILITY)
                    val result = BridgeJson.parseFinalResult(root.executeJson(BridgeJson.encodeRequest(request)), request.requestId)
                    if (result.status != BridgeResultStatus.Success || settings.readNow().rootAccessMode == RootAccessMode.Disabled) emptyList()
                    else result.artifacts.filter { it.label == "privileged_removable_mount" }.map {
                        PrivilegedMountObservation(it.path, it.metadata["identity"].orEmpty(), it.metadata["access"].orEmpty(), it.metadata["filesystem"].orEmpty(), it.metadata["free_bytes"]?.toLongOrNull(), it.metadata["max_file_bytes"]?.toLongOrNull())
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { emptyList() }
        } else emptyList()
        publicCatalog + RemovableVolumePolicy.privilegedCatalog(mounts, rootEnabled && settings.readNow().rootAccessMode != RootAccessMode.Disabled)
    }

    fun archiveSearchRoots(context: Context, rootAvailable: Boolean): List<String> =
        AndroidStorageAccessManager(context.stableApplicationContext()).archiveSearchRoots(rootAvailable)

    fun operationCoordinator(context: Context): BkxOperationCoordinator = coordinatorInstance ?: synchronized(this) {
        coordinatorInstance ?: BkxOperationCoordinator(
            context = context.stableApplicationContext(),
            backendPort = backendPort(context),
            runSummaryStore = runSummaryStore(context),
            operationStateStore = operationStateStore(context),
            requestBaseDirectoryPath = context.stableApplicationContext().filesDir.resolve("bkx/requests").absolutePath,
            progressPreferenceProvider = { sharedSettingsStore(context.stableApplicationContext()).readNow().progressPreference },
            providerDestinationPort = providerDestination(context),
            taskerConditionPublisher = taskerConditionPublisher(context),
        ).also { coordinatorInstance = it }
    }


    fun automationEngine(context: Context): BkxAutomationEngine = automationEngineInstance ?: synchronized(this) {
        automationEngineInstance ?: BkxAutomationEngine(
            operationPort = CoordinatorAutomationOperationPort(operationCoordinator(context), runSummaryStore(context)),
            stateStore = SharedPreferencesAutomationStateStore(context.stableApplicationContext()),
            driveRefreshPort = GoogleManagedDriveRefreshPort(googleDriveAuthorizationManager(context)),
            chrootSavedJobPort = ChrootctlSavedJobExecutor(
                readiness = chrootctlReadinessPort(context),
                bridge = chrootctlBridgePort(context),
                coordinator = chrootctlExportCoordinator(context),
                driveRefresh = GoogleManagedDriveRefreshPort(googleDriveAuthorizationManager(context)),
            ),
        ).also { automationEngineInstance = it }
    }


    fun resetForTests() = synchronized(this) {
        applicationRuntimeInstance?.shutdownForTests()
        applicationRuntimeInstance = null
        coordinatorInstance = null
        backendInstance = null
        chrootctlBridgePortInstance = null
        chrootctlExportCoordinatorInstance = null
        chrootctlImportCoordinatorInstance = null
        chrootctlImportHandoffInstance = null
        chrootctlArtifactHandoffInstance = null
        chrootctlReadinessPortInstance = null
        rootClientInstance?.release()
        rootClientInstance = null
        runStoreInstance = null
        operationStoreInstance = null
        settingsStoreInstance = null
        savedJobStoreInstance = null
        providerStagingInstance = null
        googleDriveManagerInstance = null
        automationEngineInstance = null
        taskerConditionStoreInstance = null
        taskerConditionPublisherInstance = null
    }

    private fun sharedSettingsStore(context: Context): SharedPreferencesSettingsStore = settingsStoreInstance ?: synchronized(this) {
        settingsStoreInstance ?: SharedPreferencesSettingsStore(context.stableApplicationContext()).also { settingsStoreInstance = it }
    }
}
