package com.mikeyphw.bkx.android.embedded

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import android.os.Parcel
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.luminance
import com.mikeyphw.bkx.android.app.ui.theme.BkxTheme
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.app.BkxAppViewModel
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.BuildConfig
import com.mikeyphw.bkx.android.app.drive.GoogleDriveAuthorizationManager
import com.mikeyphw.bkx.android.app.drive.GoogleDriveAuthorizationOutcome
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestFiles
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.files.DirectoryProjectionCriteria
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.core.operations.InMemoryOperationStateStore
import com.mikeyphw.bkx.android.core.runs.InMemoryRunSummaryStore
import com.mikeyphw.bkx.android.core.settings.BkxSettings
import com.mikeyphw.bkx.android.core.settings.InMemorySettingsStore
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import com.mikeyphw.bkx.android.root.RootBkxServiceClient
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real on-device ViewModel -> backend JSON/files -> route -> packaged Go session.
 * Root qualification is opt-in, must use an already authorized debug installation,
 * and never falls back to local execution. No existing user files are selected. */
@RunWith(AndroidJUnit4::class)
class ProductionDirectoryIntegrationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    /** Observe a resumed real Activity and the actual Compose palette, not the launcher. */
    @Test fun instrumentationProfileMatchesDevice() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Matrix-only test", args.getString("bkxIqProfile") != null)
        val profile = requireNotNull(args.getString("bkxIqProfile"))
        val api = requireNotNull(args.getString("bkxIqApi")).toInt()
        check(profile in setOf("standard", "compact", "landscape", "dark"))
        assertEquals(api, Build.VERSION.SDK_INT)
        val landscape = profile == "landscape"
        val dark = profile == "dark"
        val rotation = if (landscape) android.app.UiAutomation.ROTATION_FREEZE_90 else android.app.UiAutomation.ROTATION_FREEZE_0
        fun lockRotation() { check(instrumentation.uiAutomation.setRotation(rotation)) { "Matrix rotation freeze refused" } }
        lockRotation()
        val palette = java.util.concurrent.atomic.AtomicReference<Pair<Boolean, Float>?>(null)
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            var contentActivity: androidx.activity.ComponentActivity? = null
            val expectedWidth = when (profile) { "compact" -> 320; "landscape" -> 840; else -> 390 }
            val expectedHeight = when (profile) { "compact" -> 720; "landscape" -> 390; else -> 840 }
            val expectedFont = if (profile == "compact") 1.6f else 1.0f
            val expectedOrientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            val expectedNight = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            var stable = 0
            var witness = "unobserved"
            for (sample in 0 until 60) {
                instrumentation.waitForIdleSync()
                var matches = false
                scenario.onActivity { activity ->
                    if (contentActivity !== activity) {
                        contentActivity = activity
                        palette.set(null)
                        activity.setContent {
                            BkxTheme(dynamicColor = false) {
                                val systemDark = isSystemInDarkTheme()
                                val luminance = MaterialTheme.colorScheme.surface.luminance()
                                SideEffect { palette.set(systemDark to luminance) }
                            }
                        }
                    }
                    val cfg = activity.resources.configuration
                    @Suppress("DEPRECATION")
                    val display = activity.windowManager.defaultDisplay
                    val real = android.graphics.Point()
                    @Suppress("DEPRECATION")
                    display.getRealSize(real)
                    val theme = palette.get()
                    val night = cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    witness = "orientation=${cfg.orientation},rotation=${display.rotation},size=${real.x}x${real.y},viewport=${cfg.screenWidthDp}x${cfg.screenHeightDp},density=${cfg.densityDpi},font=${cfg.fontScale},night=$night,palette=$theme"
                    matches = activity.hasWindowFocus() && cfg.densityDpi == 320 &&
                        kotlin.math.abs(cfg.fontScale - expectedFont) < 0.01f && cfg.orientation == expectedOrientation &&
                        display.rotation == (if (landscape) android.view.Surface.ROTATION_90 else android.view.Surface.ROTATION_0)
                    matches = matches && real.x == expectedWidth * 2 && real.y == expectedHeight * 2 &&
                        cfg.screenWidthDp in (expectedWidth - 80)..expectedWidth &&
                        cfg.screenHeightDp in (expectedHeight - 100)..expectedHeight && night == expectedNight &&
                        theme != null && theme.first == dark && (theme.second < 0.5f) == dark
                }
                stable = if (matches) stable + 1 else 0
                if (stable == 2) return
                if (sample == 10 || sample == 25) lockRotation()
                android.os.SystemClock.sleep(250)
            }
            throw AssertionError("Matrix Activity configuration did not converge: $witness")
        }
    }

    @Test fun appOwnedProjectionAndReplay() = runBlocking {
        exerciseProjection(RootAccessMode.Disabled)
    }

    @Test fun privilegedBinderProjectionAndReplay() = runBlocking {
        requireRootQualification()
        exerciseProjection(RootAccessMode.Required)
    }

    @Test fun privilegedBinderEarlyCancellationAndIndependentRequest() = runBlocking {
        requireRootQualification()
        val client = RootBkxServiceClient(context)
        val fixture = fixtureDirectory()
        try {
            assertTrue("Root must already be authorized", client.rootAvailable())
            fixture.resolve("kept.zip").writeText("directory integration fixture")
            val cancelledId = "device-cancel-${UUID.randomUUID()}"
            val ack = BridgeJson.parseFinalResult(client.cancelJson(cancelledId), cancelledId)
            assertEquals(BridgeResultStatus.Success, ack.status)
            fun listing(id: String) = BridgeRequestEnvelope(requestId = id, operation = "filesystem.list", payload = buildJsonObject {
                put("path", fixture.path)
                put("limit", 64)
                put("offset", 0)
                put("show_hidden", true)
                put("directory_page_metadata", true)
                put("directory_adaptive_pages", true)
                put("directory_snapshot_id", UUID.randomUUID().toString())
            })
            val cancelled = BridgeJson.parseFinalResult(client.executeCancellableJson(BridgeJson.encodeRequest(listing(cancelledId))) { false }, cancelledId)
            assertEquals(BridgeResultStatus.Cancelled, cancelled.status)
            assertTrue(cancelled.artifacts.isEmpty())
            val next = listing("device-next-${UUID.randomUUID()}")
            val raw = client.executeCancellableJson(BridgeJson.encodeRequest(next)) { false }
            val result = BridgeJson.parseFinalResult(raw, next.requestId)
            assertEquals(result.summary, BridgeResultStatus.Success, result.status)
            assertEquals(2, result.directoryPage?.version)
            assertEquals(listOf(fixture.resolve("kept.zip").path), result.artifacts.map { it.path })
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { client.release() }
            fixture.deleteRecursively()
        }
    }

    /** The active root Binder transaction and the blocked waiter use the same
     * real client and UID-0 service. Fail if overlap cannot actually be witnessed;
     * a finished operation is not evidence of in-flight cancellation. */
    @Test fun privilegedBinderActiveCancellationAndQueuedSupersession() = runBlocking {
        requireRootQualification()
        val client = RootBkxServiceClient(context)
        val fixture = fixtureDirectory()
        try {
            assertTrue("Root must already be authorized", client.rootAvailable())
            client.readinessJson()
            val large = fixture.resolve("large").also { check(it.mkdir()) }
            val small = fixture.resolve("small").also { check(it.mkdir()) }
            check(small.resolve("kept.zip").createNewFile())
            withContext(Dispatchers.IO) {
                repeat(12000) { check(large.resolve("item-$it.zip").createNewFile()) }
            }
            fun request(path: File) = BridgeRequestEnvelope(requestId = "device-active-${UUID.randomUUID()}",
                operation = "filesystem.list", payload = buildJsonObject {
                    put("path", path.path); put("limit", 64); put("offset", 0); put("show_hidden", true)
                    put("directory_page_metadata", true); put("directory_adaptive_pages", true)
                    put("directory_snapshot_id", UUID.randomUUID().toString())
                })
            val active = request(large)
            val running = async(Dispatchers.IO) {
                BridgeJson.parseFinalResult(client.executeCancellableJson(BridgeJson.encodeRequest(active)) { false }, active.requestId)
            }
            withTimeout(30_000) {
                while (true) {
                    check(!running.isCompleted) { "Listing ended before active Binder progress could be witnessed" }
                    val progress = BridgeJson.parseProgress(client.progressCancellableJson(active.requestId), active.requestId)
                    if (progress != null && progress.phase !in setOf("success", "failure", "cancelled")) break
                    delay(10)
                }
            }
            val waiter = request(small)
            val observedWait = CompletableDeferred<Unit>()
            val superseded = AtomicBoolean(false)
            val queued = async(Dispatchers.IO) {
                val raw = client.executeCancellableJson(BridgeJson.encodeRequest(waiter)) {
                    observedWait.complete(Unit)
                    superseded.get()
                }
                BridgeJson.parseFinalResult(raw, waiter.requestId)
            }
            withTimeout(10_000) { observedWait.await() }
            assertFalse("Active listing must still own the serialized root lane", running.isCompleted)
            assertFalse("Waiter must not already be terminal", queued.isCompleted)
            superseded.set(true)
            val rejected = withTimeout(10_000) { queued.await() }
            assertEquals(BridgeResultStatus.Cancelled, rejected.status)
            assertTrue(rejected.artifacts.isEmpty())
            assertFalse("Waiter supersession must not finish the active listing", running.isCompleted)
            val ack = BridgeJson.parseFinalResult(client.cancelCancellableJson(active.requestId), active.requestId)
            assertEquals(BridgeResultStatus.Success, ack.status)
            val cancelled = withTimeout(60_000) { running.await() }
            assertEquals("An acknowledgement alone does not prove cancellation", BridgeResultStatus.Cancelled, cancelled.status)
            assertTrue(cancelled.artifacts.isEmpty())
            val fresh = request(small)
            val result = BridgeJson.parseFinalResult(client.executeCancellableJson(BridgeJson.encodeRequest(fresh)) { false }, fresh.requestId)
            assertEquals(result.summary, BridgeResultStatus.Success, result.status)
            assertEquals(listOf(small.resolve("kept.zip").path), result.artifacts.map { it.path })
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { client.release() }
            withContext(NonCancellable + Dispatchers.IO) { fixture.deleteRecursively() }
        }
    }

    @Test fun appOwnedBackendPublicationAndEarlyCancellation() = runBlocking {
        val fixture = fixtureDirectory()
        val gateway = GoNativeGateway(context)
        val rootClient = RootBkxServiceClient(context)
        val backend = EmbeddedBkxBackend(RootAwareGateway(gateway, rootClient) { RootAccessMode.Disabled })
        try {
            val rows = fixture.resolve("rows").also { check(it.mkdir()) }
            val file = rows.resolve("kept.zip").also { check(it.createNewFile()) }
            val request = listingRequest(rows)
            val paths = requestFiles(fixture, request)
            assertTrue(backend.cancelListing(request.requestId, paths.cancelFilePath).accepted)
            assertTrue(backend.submitCancellableListing(request, paths) { true }.accepted)
            val cancelled = BridgeJson.parseFinalResult(File(paths.resultFilePath).readText(), request.requestId)
            assertEquals(BridgeResultStatus.Cancelled, cancelled.status)
            assertTrue(cancelled.artifacts.isEmpty())
            val fresh = listingRequest(rows)
            val freshPaths = requestFiles(fixture, fresh)
            assertTrue(backend.submitCancellableListing(fresh, freshPaths) { false }.accepted)
            val published = File(freshPaths.resultFilePath).readText()
            assertEquals(fresh, BridgeJson.json.decodeFromString(BridgeRequestEnvelope.serializer(), File(freshPaths.requestFilePath).readText()))
            val result = BridgeJson.parseFinalResult(published, fresh.requestId)
            assertEquals(result.summary, BridgeResultStatus.Success, result.status)
            assertEquals(listOf(file.path), result.artifacts.map { it.path })
            assertTrue(fixture.walkTopDown().none { it.name.contains(".tmp-") })
            // These negative assertions use the real strict bridge decoder; they
            // do not pretend a malformed reply was emitted by the native engine.
            assertTrue(runCatching { BridgeJson.parseFinalResult(published + published, fresh.requestId) }.isFailure)
            assertTrue(runCatching { BridgeJson.parseFinalResult(published, request.requestId) }.isFailure)
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { rootClient.release() }
            withContext(NonCancellable + Dispatchers.IO) { gateway.close(); check(fixture.deleteRecursively()) }
        }
    }

    @Test fun appOwnedCancellationAndBackupIsolation() = runBlocking {
        exerciseBackupIsolation(false)
    }

    @Test fun privilegedBackupAndQueuedListingIsolation() = runBlocking {
        requireRootQualification()
        exerciseBackupIsolation(true)
    }

    /** Opt-in, read-only live fixture; never enumerate the account root or create
     * remote objects. The operator prepares the exact synthetic roster via the
     * already authorized app and does not supply tokens to instrumentation. */
    @Test fun liveManagedDriveCancellationAndBackupIsolation() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Live Drive requires explicit operator opt-in", args.getString("bkxLiveDriveQualification") == "true")
        assertEquals("embedded", BuildConfig.FLAVOR)
        assertEquals("arm64-v8a", GoNativeGateway.ABI)
        val fixture = requireNotNull(args.getString("bkxDriveFixture"))
        require(Regex("bkx-iq-[a-f0-9]{32}").matches(fixture)) { "Expected dedicated synthetic Drive fixture" }
        val remote = "rclone://bkx-google-drive/$fixture"
        val manager = GoogleDriveAuthorizationManager(context)
        // No consent UI launched, no credentials passed in args or output.
        check(manager.hasManagedConfiguration()) { "Operator must authorize the test account first" }
        suspend fun refresh() {
            val outcome = CompletableDeferred<GoogleDriveAuthorizationOutcome>()
            val release = withContext(Dispatchers.Main.immediate) { manager.authorize(showConnecting = false) { outcome.complete(it) } }
            try {
                check(withTimeout(60_000) { outcome.await() } == GoogleDriveAuthorizationOutcome.Connected) { "Managed Drive refresh did not complete" }
            } finally { release() }
        }
        refresh()
        exerciseBackupIsolation(false, "$remote/large")
        refresh()
        val gateway = GoNativeGateway(context)
        val rootClient = RootBkxServiceClient(context)
        var vm: BkxAppViewModel? = null
        val requests = context.cacheDir.resolve("iq-drive-${UUID.randomUUID()}")
        try {
            val backend = EmbeddedBkxBackend(RootAwareGateway(gateway, rootClient) { RootAccessMode.Disabled })
            val active = withContext(Dispatchers.Main.immediate) {
                BkxAppViewModel(backend, InMemoryRunSummaryStore(), InMemoryOperationStateStore(),
                    InMemorySettingsStore(BkxSettings(rootAccessMode = RootAccessMode.Disabled)),
                    googleDriveAuthorizationManager = manager, requestBaseDirectoryPath = requests.path)
            }
            vm = active
            check(withTimeout(60_000) { active.state.first { it.readiness !is BackendReadiness.Checking && !it.isRefreshing }.readiness } is BackendReadiness.Ready)
            suspend fun event(value: BkxHomeEvent) = withContext(Dispatchers.Main.immediate) { active.onEvent(value) }
            suspend fun page(path: String, offset: Int): FilesystemBrowserUiState {
                val value = withTimeout(90_000) { active.state.first { it.filesystemBrowser.let { b ->
                    b.currentPath == path && (b.error != null || (b.listingCurrent && b.windowStart == offset))
                } }.filesystemBrowser }
                check(value.error == null) { "Managed Drive listing failed" }
                return value
            }
            val large = "$remote/large"
            event(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.Archive, large))
            val first = page(large, 0)
            assertEquals(2, first.listingVersion)
            assertEquals(2048, first.listingTotal)
            val next = requireNotNull(first.nextPageRequest())
            event(BkxHomeEvent.LoadFilesystemPage(next))
            val second = page(large, next.offset)
            check(second.listingSnapshotId == first.listingSnapshotId && second.entries.isNotEmpty()) { "Managed Drive continuation failed" }
            check((first.entries + second.entries).all { Regex("item-[0-9]{4}\\.zip").matches(it.name) }) { "Unexpected remote fixture content" }
            val replay = requireNotNull(second.previousWindowRequest())
            event(BkxHomeEvent.LoadFilesystemPage(replay))
            var current = page(large, 0)
            check(current.entries == first.entries) { "Managed Drive replay differs" }
            val observed = current.entries.map { it.name }.toMutableList()
            while (current.nextPageRequest() != null) {
                val continuation = requireNotNull(current.nextPageRequest())
                check(continuation.offset == observed.size) { "Unexpected remote continuation" }
                event(BkxHomeEvent.LoadFilesystemPage(continuation))
                current = page(large, continuation.offset)
                check(current.listingSnapshotId == first.listingSnapshotId && current.entries.isNotEmpty()) { "Remote snapshot changed" }
                observed.addAll(current.entries.map { it.name })
                check(observed.size <= 2048) { "Remote fixture exceeded bound" }
            }
            val expected = (0 until 2048).map { String.format(Locale.ROOT, "item-%04d.zip", it) }.toSet()
            check(observed.size == expected.size && observed.toSet() == expected) { "Remote fixture roster differs" }
            val small = "$remote/small"
            event(BkxHomeEvent.NavigateFilesystem(small))
            check(page(small, 0).entries.map { it.name } == listOf("kept.zip")) { "Managed Drive recovery fixture mismatch" }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                vm?.onEvent(BkxHomeEvent.CloseFilesystemBrowser)
                vm?.viewModelScope?.cancel()
                rootClient.release()
            }
            withContext(NonCancellable + Dispatchers.IO) { gateway.close(); requests.deleteRecursively() }
        }
    }

    private fun listingRequest(path: File) = listingRequest(path.canonicalPath)

    private fun listingRequest(path: String) = BridgeRequestEnvelope(
        requestId = "iq-list-${UUID.randomUUID()}", operation = "filesystem.list", payload = buildJsonObject {
            put("path", path); put("limit", 64); put("offset", 0); put("show_hidden", true)
            put("directory_page_metadata", true); put("directory_adaptive_pages", true)
            put("directory_snapshot_id", UUID.randomUUID().toString())
        })

    private fun requestFiles(parent: File, request: BridgeRequestEnvelope): BridgeRequestFiles {
        val dir = parent.resolve(request.requestId).also { check(it.mkdir()) }
        return BridgeRequestFiles(request.requestId, dir.resolve("request.json").path, dir.resolve("result.json").path,
            dir.resolve("progress.json").path, dir.resolve("cancel.json").path)
    }

    /** A real backup must be active before we supersede a listing. The privileged
     * client serializes execution, so the listing must leave its queue without
     * interrupting that backup. The local client admits simultaneous dispatch. */
    private suspend fun exerciseBackupIsolation(privileged: Boolean, remoteDirectory: String? = null) {
        check(!privileged || remoteDirectory == null)
        val metrics = InstrumentationBaselineMetrics(context)
        val fixture = fixtureDirectory()
        val gateway = GoNativeGateway(context)
        val client = RootBkxServiceClient(context)
        var safeToRemove = true
        var privilegedDestination: File? = null
        try {
            if (privileged) {
                assertTrue("Root must already be authorized", client.rootAvailable())
                client.readinessJson()
            } else {
                assertTrue(gateway.isAvailable())
                gateway.readinessJson()
            }
            suspend fun execute(request: BridgeRequestEnvelope, onReturned: () -> Unit = {},
                superseded: () -> Boolean = { false }): BridgeResultEnvelope {
                val raw = if (privileged) client.executeCancellableJson(BridgeJson.encodeRequest(request), superseded)
                    else gateway.executeCancellableJson(BridgeJson.encodeRequest(request), superseded)
                onReturned()
                return BridgeJson.parseFinalResult(raw, request.requestId)
            }
            suspend fun progress(id: String) = BridgeJson.parseProgress(
                if (privileged) client.progressCancellableJson(id) else gateway.progressJson(id), id)
            val source = fixture.resolve("payload.bin")
            val privateDestination = fixture.resolve("archives").also { check(it.mkdir()) }
            // The app owns its private files, but the root engine runs as UID 0.
            // Keep the source private; publish the privileged archive only to a
            // newly created app-specific shared-media fixture, never Android/data.
            val destination = if (privileged) {
                privilegedArchiveDestination().also { privilegedDestination = it }
            } else privateDestination
            val rows = fixture.resolve("rows").also { check(it.mkdir()) }
            val small = fixture.resolve("small").also { check(it.mkdir()) }
            check(small.resolve("kept.zip").createNewFile())
            withContext(Dispatchers.IO) {
                // Bounded deterministic incompressible payload gives a meaningful
                // overlap window without sleeping inside or replacing production code.
                val random = java.util.Random(130014L)
                val bytes = ByteArray(1024 * 1024)
                val payloadMiB = if (privileged || remoteDirectory != null) 512 else 128
                source.outputStream().buffered().use { stream ->
                    repeat(payloadMiB) { random.nextBytes(bytes); stream.write(bytes) }
                }
                if (!privileged && remoteDirectory == null) repeat(20000) { check(rows.resolve("item-$it.zip").createNewFile()) }
            }
            fun backupPayload(output: File) = buildJsonObject {
                put("sources", buildJsonArray { add(buildJsonObject { put("staged_path", source.path) }) })
                put("destination", buildJsonObject { put("path", output.path) })
                put("archive", buildJsonObject {
                    put("archive_name", "isolated"); put("compression", "gzip")
                    put("verification", buildJsonObject { put("verify_after_create", true) })
                })
            }
            if (privileged) {
                val denied = execute(BridgeRequestEnvelope(
                    requestId = "iq-protected-plan-${UUID.randomUUID()}", operation = "backup.plan",
                    payload = backupPayload(privateDestination),
                ))
                assertEquals("Root must not publish into app-private data", BridgeResultStatus.Failure, denied.status)
                assertTrue(denied.summary.orEmpty().contains("Refusing protected local filesystem destination"))
                assertTrue("Protected destination must remain empty", privateDestination.list()?.isEmpty() == true)
            }
            val payload = backupPayload(destination)
            val plan = BridgeRequestEnvelope(requestId = "iq-plan-${UUID.randomUUID()}", operation = "backup.plan", payload = payload)
            val planned = execute(plan)
            assertEquals(planned.summary, BridgeResultStatus.Success, planned.status)
            val token = requireNotNull(planned.artifacts.first().sha256)
            val create = BridgeRequestEnvelope(requestId = "iq-backup-${UUID.randomUUID()}", operation = "backup.create", payload = buildJsonObject {
                payload.forEach { (key, value) -> put(key, value) }
                put("plan_request_id", plan.requestId); put("plan_token", token)
            })
            val created = coroutineScope {
                safeToRemove = false
                // Capture the transport return in its own coroutine, not when the
                // observing coroutine happens to resume after awaiting cancellation.
                val backupReturnedAt = AtomicLong(0)
                val listingReturnedAt = AtomicLong(0)
                val supersededAt = AtomicLong(0)
                fun nowNs() = android.os.SystemClock.elapsedRealtimeNanos()
                val backup = async(Dispatchers.IO) {
                    execute(create, onReturned = { backupReturnedAt.set(nowNs()) })
                }
                try {
                    withTimeout(30_000) {
                        while (true) {
                            check(!backup.isCompleted) { "Backup finished before overlap was observed" }
                            val p = progress(create.requestId)
                            if (p?.phase == "archiving") break
                            delay(10)
                        }
                    }
                    val overlapStart = metrics.now()
                    val listing = if (remoteDirectory != null) listingRequest(remoteDirectory) else listingRequest(if (privileged) small else rows)
                    val superseded = AtomicBoolean(false)
                    val entered = CompletableDeferred<Unit>()
                    val waiting = async(Dispatchers.IO) {
                        execute(listing, onReturned = { listingReturnedAt.set(nowNs()) }) {
                            entered.complete(Unit)
                            superseded.get()
                        }
                    }
                    withTimeout(10_000) { entered.await() }
                    assertFalse("Backup must remain active at listing admission", backup.isCompleted)
                    var cancelStart = metrics.now()
                    if (privileged) {
                        assertFalse("Listing must be queued behind active backup", waiting.isCompleted)
                        assertEquals("Queued listing must not have an active privileged route", "null",
                            client.progressCancellableJson(listing.requestId))
                        supersededAt.set(nowNs())
                        assertEquals("Backup returned before supersession was requested", 0L, backupReturnedAt.get())
                        superseded.set(true)
                    } else {
                        withTimeout(30_000) {
                            while (true) {
                                check(!waiting.isCompleted && !backup.isCompleted) { "Concurrent native progress was not witnessed" }
                                val p = progress(listing.requestId)
                                if (p != null && (if (remoteDirectory != null) p.phase == "remote-listing" else p.phase !in setOf("success", "failure", "cancelled"))) break
                                delay(5)
                            }
                        }
                        cancelStart = metrics.now()
                        val ack = BridgeJson.parseFinalResult(gateway.cancelJson(listing.requestId), listing.requestId)
                        assertEquals(BridgeResultStatus.Success, ack.status)
                    }
                    val stopped = withTimeout(30_000) { waiting.await() }
                    metrics.elapsed("cancellation_ns", cancelStart)
                    assertEquals("Expected cancelled directory result", BridgeResultStatus.Cancelled, stopped.status)
                    assertTrue(stopped.artifacts.isEmpty())
                    if (privileged) {
                        // This is the client-generated cancellation envelope, not a
                        // native listing result. The queue contract test separately
                        // verifies that the dispatch callback is never invoked.
                        assertEquals("Expected client-side dispatch suppression",
                            "Privileged request cancellation recorded or dispatch suppressed.", stopped.summary)
                    }
                    withTimeout(120_000) { backup.await() }.also {
                        if (privileged) {
                            val requested = supersededAt.get()
                            val listingReturned = listingReturnedAt.get()
                            val backupReturned = backupReturnedAt.get()
                            assertTrue("Queued supersession must return before backup terminates " +
                                "(requested_ns=$requested, listing_return_ns=$listingReturned, backup_return_ns=$backupReturned)",
                                requested > 0 && listingReturned >= requested && backupReturned > listingReturned)
                        }
                        metrics.elapsed("backup_overlap_ns", overlapStart)
                    }
                } finally {
                    // On an assertion failure wait for the owned backup, not an
                    // unrelated operation. If terminal completion cannot be proven,
                    // retain the fixture instead of deleting an active source.
                    withContext(NonCancellable) {
                        safeToRemove = withTimeoutOrNull(120_000) {
                            backup.join()
                            !backup.isCancelled
                        } == true
                    }
                }
            }
            assertEquals(created.summary, BridgeResultStatus.Success, created.status)
            val archive = created.artifacts.single()
            assertEquals(destination.canonicalPath, File(archive.path).canonicalFile.parent)
            val digest = requireNotNull(archive.sha256)
            assertTrue(Regex("[a-f0-9]{64}").matches(digest))
            val verify = execute(BridgeRequestEnvelope(requestId = "iq-verify-${UUID.randomUUID()}", operation = "archive.verify", payload = buildJsonObject {
                put("archive", buildJsonObject { put("path", archive.path) })
            }))
            assertEquals(verify.summary, BridgeResultStatus.Success, verify.status)
            assertEquals(digest, verify.artifacts.single().sha256)
            val fresh = execute(listingRequest(small))
            assertEquals(fresh.summary, BridgeResultStatus.Success, fresh.status)
            assertEquals(listOf(small.resolve("kept.zip").path), fresh.artifacts.map { it.path })
            metrics.finish()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { client.release() }
            withContext(NonCancellable + Dispatchers.IO) {
                gateway.close()
                if (safeToRemove) {
                    privilegedDestination?.let { cleanupPrivilegedArchiveDestination(it) }
                    check(fixture.deleteRecursively())
                }
            }
        }
    }

    // Context supplies this directory; do not infer a writable shared root or
    // accept a caller-supplied path. Root and the app must see the same fixture.
    @Suppress("DEPRECATION")
    private fun primaryMediaDirectory(): File {
        val primary = Environment.getExternalStorageDirectory().canonicalFile
        val expected = primary.resolve("Android/media/${context.packageName}").absoluteFile
        val base = context.externalMediaDirs.filterNotNull().firstOrNull {
            it.absoluteFile == expected && it.canonicalFile == expected
        } ?: error("Primary app-specific shared media directory unavailable")
        check(Environment.getExternalStorageState(base) == Environment.MEDIA_MOUNTED &&
            base.isDirectory && base.canWrite() && !OsConstants.S_ISLNK(Os.lstat(base.path).st_mode)) {
            "Primary app-specific media directory is not writable"
        }
        return base
    }

    private fun privilegedArchiveDestination(): File {
        val parent = primaryMediaDirectory()
        val dir = parent.resolve("bkx-iq-privileged-${UUID.randomUUID()}")
        check(dir.mkdir() && dir.canonicalFile == dir.absoluteFile &&
            dir.canonicalFile.parentFile == parent) { "Cannot create isolated privileged archive destination" }
        val marker = dir.resolve(".bkx-iq-owner")
        check(marker.createNewFile()) { "Cannot create privileged fixture marker" }
        marker.writeText(dir.name)
        return dir
    }

    private fun cleanupPrivilegedArchiveDestination(dir: File) {
        val parent = primaryMediaDirectory()
        check(dir.name.matches(Regex("bkx-iq-privileged-[0-9a-f-]{36}")) &&
            dir.parentFile == parent && dir.canonicalFile == dir.absoluteFile &&
            dir.isDirectory && !OsConstants.S_ISLNK(Os.lstat(dir.path).st_mode)) {
            "Privileged fixture identity changed; retain for review"
        }
        val marker = dir.resolve(".bkx-iq-owner")
        check(marker.isFile && !OsConstants.S_ISLNK(Os.lstat(marker.path).st_mode) &&
            marker.length() <= 64 && marker.readText() == dir.name) {
            "Privileged fixture ownership unverifiable; retain for review"
        }
        val members = requireNotNull(dir.listFiles())
        // The bounded fixture produces a single archive. Unknown files, links
        // or partial/split outputs require operator review, not recursive deletion.
        check(members.all { it.name in setOf(marker.name, "isolated.bakery") &&
            it.isFile && !OsConstants.S_ISLNK(Os.lstat(it.path).st_mode) }) {
            "Unexpected privileged archive members; retain for review"
        }
        members.filter { it != marker }.forEach { check(it.delete()) }
        check(marker.delete() && dir.delete())
    }

    private fun requireRootQualification() {
        assumeTrue("Root acceptance requires explicit operator opt-in (-e bkxRootQualification true)",
            InstrumentationRegistry.getArguments().getString("bkxRootQualification") == "true")
    }

    private fun fixtureDirectory(): File = context.filesDir.resolve("stgui13m-device-${UUID.randomUUID()}").canonicalFile.also {
        check(it.mkdir()) { "Cannot create isolated fixture directory" }
    }

    private suspend fun exerciseProjection(mode: RootAccessMode) {
        val metrics = InstrumentationBaselineMetrics(context)
        val fixture = fixtureDirectory()
        val requests = context.cacheDir.resolve("stgui13m-requests-${UUID.randomUUID()}")
        val gateway = GoNativeGateway(context)
        val rootClient = RootBkxServiceClient(context)
        var vm: BkxAppViewModel? = null
        try {
            assertTrue("Packaged Android Go executable is required", gateway.isAvailable())
            if (mode == RootAccessMode.Required) assertTrue("Root must already be authorized", rootClient.rootAvailable())
            // Long canonical paths force byte-budget adaptation before the row limit.
            // Each component is below the filesystem name limit; no external storage grants.
            var root = fixture
            repeat(5) { index ->
                root = root.resolve("segment-$index-" + "a".repeat(150)).also { check(it.mkdir()) }
            }
            // More than one projected page, no external storage permissions needed.
            val expected = (0 until 1202 step 2).map { String.format(Locale.ROOT, "item-%04d.ZIP", it) }.reversed()
            for (i in 0 until 1202) {
                val name = String.format(Locale.ROOT, "item-%04d.%s", i, if (i % 2 == 0) "ZIP" else "txt")
                check(root.resolve(name).createNewFile())
            }
            val other = root.resolve("other").also { check(it.mkdir()) }
            check(other.resolve("only.txt").createNewFile())
            val backend = EmbeddedBkxBackend(RootAwareGateway(gateway, rootClient) { mode })
            val active = withContext(Dispatchers.Main.immediate) {
                BkxAppViewModel(backend, InMemoryRunSummaryStore(), InMemoryOperationStateStore(),
                    InMemorySettingsStore(BkxSettings(rootAccessMode = mode)), requestBaseDirectoryPath = requests.path)
            }
            vm = active
            val readiness = withTimeout(60_000) { active.state.first { it.readiness !is BackendReadiness.Checking && !it.isRefreshing }.readiness }
            assertTrue(readiness.message, readiness is BackendReadiness.Ready)
            assertEquals(mode == RootAccessMode.Required, (readiness as BackendReadiness.Ready).isRoot)
            suspend fun event(value: BkxHomeEvent) = withContext(Dispatchers.Main.immediate) { active.onEvent(value) }
            suspend fun listing(path: String, matches: (FilesystemBrowserUiState) -> Boolean): FilesystemBrowserUiState {
                val state = withTimeout(90_000) { active.state.first { it.filesystemBrowser.let { browser ->
                    browser.currentPath == path && (browser.error != null || (browser.listingCurrent && matches(browser)))
                } }.filesystemBrowser }
                assertTrue(state.error.orEmpty(), state.error == null)
                return state
            }
            val initialStart = metrics.now()
            event(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, root.path))
            val initial = listing(root.path) { true }
            metrics.elapsed("first_page_ns", initialStart)
            assertEquals(2, initial.listingVersion)
            assertEquals(1203, initial.listingTotal)
            val criteria = DirectoryProjectionCriteria("zip", "Files", "Name", true, false, setOf("zip"), null, null, null, null)
            val wire = requireNotNull(criteria.wire())
            val projectionStart = metrics.now()
            event(BkxHomeEvent.SetFilesystemProjection(initial.requestId, root.path, initial.showHidden, wire, criteria))
            val first = listing(root.path) { it.listingProjection == wire && !it.projectionLoading }
            metrics.elapsed("projection_ns", projectionStart)
            assertEquals(2, first.listingVersion)
            assertEquals(expected.size, first.listingTotal)
            assertTrue(first.entries.isNotEmpty())
            assertEquals(expected.take(first.entries.size), first.entries.map { it.name })
            assertTrue("Long paths must trigger byte-bounded adaptation", first.entries.size < 500)
            val next = requireNotNull(first.nextPageRequest())
            assertEquals(first.entries.size, next.offset)
            val pageStart = metrics.now()
            event(BkxHomeEvent.LoadFilesystemPage(next))
            val second = listing(root.path) { it.windowStart == next.offset }
            metrics.elapsed("page_ns", pageStart)
            assertEquals(expected.drop(next.offset).take(second.entries.size), second.entries.map { it.name })
            assertEquals(first.listingSnapshotId, second.listingSnapshotId)
            val replay = requireNotNull(second.previousWindowRequest())
            val replayStart = metrics.now()
            event(BkxHomeEvent.LoadFilesystemPage(replay))
            val again = listing(root.path) { it.windowStart == 0 }
            metrics.elapsed("replay_ns", replayStart)
            assertEquals(first.entries, again.entries)
            assertEquals(first.listingSnapshotId, again.listingSnapshotId)
            val traversalStart = metrics.now()
            var currentPage = again
            val observed = currentPage.entries.map { it.name }.toMutableList()
            while (currentPage.nextPageRequest() != null) {
                val continuation = requireNotNull(currentPage.nextPageRequest())
                assertEquals(observed.size, continuation.offset)
                event(BkxHomeEvent.LoadFilesystemPage(continuation))
                currentPage = listing(root.path) { it.windowStart == continuation.offset }
                observed.addAll(currentPage.entries.map { it.name })
                assertEquals(first.listingSnapshotId, currentPage.listingSnapshotId)
                assertTrue(observed.size <= expected.size)
            }
            assertEquals(expected, observed)
            metrics.elapsed("projection_traversal_ns", traversalStart)
            // Real request/result files must be strict, matching protocol documents,
            // not a mock result injected into the ViewModel state.
            val published = requests.listFiles().orEmpty().mapNotNull { dir ->
                val requestFile = dir.resolve("request.json")
                val resultFile = dir.resolve("result.json")
                if (!requestFile.isFile || !resultFile.isFile) null else {
                    val request = BridgeJson.json.decodeFromString(BridgeRequestEnvelope.serializer(), requestFile.readText())
                    if (request.operation != "filesystem.list") null else {
                        val raw = resultFile.readText()
                        // AIDL String uses UTF-16 Parcel encoding, not UTF-8 JSON bytes.
                        // Leave headroom above the 256 KiB artifact budget for the envelope.
                        val parcel = Parcel.obtain()
                        try {
                            parcel.writeString(raw)
                            assertTrue("Oversized directory reply: ${parcel.dataSize()} bytes", parcel.dataSize() <= 576 * 1024)
                        } finally { parcel.recycle() }
                        request to BridgeJson.parseFinalResult(raw, request.requestId)
                    }
                }
            }
            assertTrue("Expected initial, projected, continuation and replay result files", published.size >= 4)
            assertTrue(published.all { (_, result) -> result.status == BridgeResultStatus.Success && result.directoryPage?.version == 2 })
            assertTrue(published.any { (request, _) -> request.payload["directory_replay"]?.toString() == "true" })
            val obsolete = requireNotNull(again.nextPageRequest())
            event(BkxHomeEvent.NavigateFilesystem(other.path))
            val current = listing(other.path) { true }
            assertEquals(listOf("only.txt"), current.entries.map { it.name })
            event(BkxHomeEvent.LoadFilesystemPage(obsolete))
            val unchanged = active.state.value.filesystemBrowser
            assertEquals(current.listingRevision, unchanged.listingRevision)
            assertEquals(current.entries, unchanged.entries)
            assertNotNull(unchanged.listingSnapshotId)
            assertFalse(unchanged.canSelect(root.resolve(expected.first()).path, false))
            if (metrics.enabled) metrics.value("request_files_bytes", requests.walkTopDown().filter { it.isFile }.sumOf { it.length() })
            metrics.finish()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                vm?.onEvent(BkxHomeEvent.CloseFilesystemBrowser)
                vm?.viewModelScope?.cancel()
                rootClient.release()
            }
            withContext(NonCancellable + Dispatchers.IO) {
                gateway.close()
                fixture.deleteRecursively()
                requests.deleteRecursively()
            }
        }
    }
}
