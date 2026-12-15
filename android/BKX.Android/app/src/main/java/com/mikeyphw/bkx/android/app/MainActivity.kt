package com.mikeyphw.bkx.android.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.mikeyphw.bkx.android.app.di.DefaultBackendGraph
import com.mikeyphw.bkx.android.app.runtime.BkxStartupIngress
import com.mikeyphw.bkx.android.app.service.BkxOperationForegroundService
import com.mikeyphw.bkx.android.feature.home.BkxAndroidApp

class MainActivity : ComponentActivity() {
    private val viewModel: BkxAppViewModel by viewModels {
        BkxAppViewModelFactory(
            backendPort = DefaultBackendGraph.backendPort(this),
            operationCoordinator = DefaultBackendGraph.operationCoordinator(this),
            runSummaryStore = DefaultBackendGraph.runSummaryStore(this),
            operationStateStore = DefaultBackendGraph.operationStateStore(this),
            settingsStore = DefaultBackendGraph.settingsStore(this),
            providerStagingPort = DefaultBackendGraph.providerStaging(this),
            providerDestinationPort = DefaultBackendGraph.providerDestination(this),
            googleDriveAuthorizationManager = DefaultBackendGraph.googleDriveAuthorizationManager(this),
            archiveRootsProvider = { rooted -> DefaultBackendGraph.archiveSearchRoots(this, rooted) },
            storageCatalogProvider = { readiness -> DefaultBackendGraph.storageCatalog(this, readiness) },
            storageLibraryStore = com.mikeyphw.bkx.android.app.store.SharedPreferencesStorageLibraryStore(this),
            pickerPreferenceStore = com.mikeyphw.bkx.android.app.store.SharedPreferencesPickerStore(this),
            requestBaseDirectoryPath = filesDir.resolve("bkx/requests").absolutePath,
            applicationRuntime = DefaultBackendGraph.applicationRuntime(this),
            chrootctlReadinessPort = DefaultBackendGraph.chrootctlReadinessPort(this),
            chrootctlBridgePort = DefaultBackendGraph.chrootctlBridgePort(this),
            chrootctlExportCoordinator = DefaultBackendGraph.chrootctlExportCoordinator(this),
            chrootctlImportCoordinator = DefaultBackendGraph.chrootctlImportCoordinator(this),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DefaultBackendGraph.applicationRuntime(this).startAfterAuthorizedIngress(BkxStartupIngress.InteractiveUi)
        handleReconnectIntent(intent)
        handleDeepLinkIntent(intent)
        setContent {
            BkxAndroidApp(viewModel = viewModel)
        }
    }


    override fun onResume() {
        super.onResume()
        DefaultBackendGraph.applicationRuntime(this).startAfterAuthorizedIngress(BkxStartupIngress.InteractiveResume)
        viewModel.onEvent(BkxHomeEvent.RevalidateCapabilities)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleReconnectIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.dataString?.let { viewModel.onEvent(BkxHomeEvent.OpenDeepLink(it)) }
        }
    }

    private fun handleReconnectIntent(intent: Intent?) {
        BkxOperationForegroundService.reconnectRequestId(intent)?.let { requestId ->
            viewModel.onEvent(BkxHomeEvent.FocusActiveOperation(requestId))
        }
    }
}
