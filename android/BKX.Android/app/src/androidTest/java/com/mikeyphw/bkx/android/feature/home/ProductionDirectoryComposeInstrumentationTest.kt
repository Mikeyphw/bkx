package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import com.mikeyphw.bkx.android.app.ui.theme.BkxTheme
import com.mikeyphw.bkx.android.embedded.InstrumentationBaselineMetrics
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.app.BkxAppViewModel
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.core.operations.InMemoryOperationStateStore
import com.mikeyphw.bkx.android.core.runs.InMemoryRunSummaryStore
import com.mikeyphw.bkx.android.core.settings.BkxSettings
import com.mikeyphw.bkx.android.core.settings.InMemorySettingsStore
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import com.mikeyphw.bkx.android.embedded.EmbeddedBkxBackend
import com.mikeyphw.bkx.android.embedded.GoNativeGateway
import com.mikeyphw.bkx.android.embedded.RootAwareGateway
import com.mikeyphw.bkx.android.root.RootBkxServiceClient
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Unlike the presentation fixtures, this uses real ViewModel state and events,
 * Android JSON publication, the app-owned route, and the packaged Go executable. */
class ProductionDirectoryComposeInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun nativeSearchAndNavigationRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val metrics = InstrumentationBaselineMetrics(context)
        val fixture = context.filesDir.resolve("iq-compose-${UUID.randomUUID()}").canonicalFile
        val requests = context.cacheDir.resolve("iq-compose-requests-${UUID.randomUUID()}")
        val gateway = GoNativeGateway(context)
        val rootClient = RootBkxServiceClient(context)
        var vm: BkxAppViewModel? = null
        try {
            assertTrue(gateway.isAvailable())
            check(fixture.mkdir())
            val nested = fixture.resolve("nested-folder").also { check(it.mkdir()) }
            check(nested.resolve("child.txt").createNewFile())
            repeat(550) { check(fixture.resolve(String.format(Locale.ROOT, "item-%04d.txt", it)).createNewFile()) }
            check(fixture.resolve("zz-needle.zip").createNewFile())
            val backend = EmbeddedBkxBackend(RootAwareGateway(gateway, rootClient) { RootAccessMode.Disabled })
            composeRule.runOnIdle {
                vm = BkxAppViewModel(backend, InMemoryRunSummaryStore(), InMemoryOperationStateStore(),
                    InMemorySettingsStore(BkxSettings(rootAccessMode = RootAccessMode.Disabled)), requestBaseDirectoryPath = requests.path)
            }
            val active = requireNotNull(vm)
            composeRule.waitUntil(timeoutMillis = 60_000) {
                active.state.value.let { it.readiness is BackendReadiness.Ready && !it.isRefreshing }
            }
            val initialStart = metrics.now()
            composeRule.runOnIdle { active.onEvent(BkxHomeEvent.OpenFilesystemBrowser(FilesystemSelectionTarget.BackupSource, fixture.path)) }
            composeRule.setContent {
                val state = active.state.collectAsState().value
                BkxTheme {
                    FilesystemBrowserDialog(state.filesystemBrowser, active::onEvent, backupDraft = state.backupPlanning.draft)
                }
            }
            fun waitFor(path: String, total: Int, projected: Boolean) {
                try {
                    composeRule.waitUntil(timeoutMillis = 60_000) {
                        active.state.value.filesystemBrowser.let {
                            it.currentPath == path && it.listingCurrent && !it.projectionLoading &&
                                it.listingTotal == total && it.listingProjection.isNotEmpty() == projected
                        }
                    }
                } catch (exc: ComposeTimeoutException) {
                    val observed = active.state.value.filesystemBrowser
                    throw AssertionError("Directory convergence failed: targetMatched=${observed.currentPath == path}, current=${observed.listingCurrent}, loading=${observed.loading}, projectionLoading=${observed.projectionLoading}, total=${observed.listingTotal}, projected=${observed.listingProjection.isNotEmpty()}, hasError=${observed.error != null}", exc)
                }
            }
            // Real clipped geometry, not merely the presence of a composed lazy item.
            // Wait for the dialog/IME layout to settle before the one exact keyed scroll.
            val density = context.resources.displayMetrics.density
            fun revealEntry(path: String) {
                val listTag = "storage-picker-directory-list"
                val entryTag = "storage-entry:$path"
                fun heightPx(tag: String): Float =
                    composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.height ?: 0f
                try {
                    composeRule.waitUntil(timeoutMillis = 10_000) { heightPx(listTag) >= 64f * density - 1f }
                } catch (exc: ComposeTimeoutException) {
                    throw AssertionError("Directory viewport too short after IME dismissal: heightPx=${heightPx(listTag)}, requiredDp=64", exc)
                }
                composeRule.onNodeWithTag(listTag).performScrollToKey("entry:$path")
                try {
                    composeRule.waitUntil(timeoutMillis = 10_000) { heightPx(entryTag) >= 48f * density - 1f }
                } catch (exc: ComposeTimeoutException) {
                    throw AssertionError("Directory row did not become reachable: viewportPx=${heightPx(listTag)}, rowPx=${heightPx(entryTag)}, requiredDp=48", exc)
                }
                composeRule.onNodeWithTag(entryTag).assertIsDisplayed()
            }
            waitFor(fixture.path, 552, false)
            metrics.elapsed("first_page_ns", initialStart)
            assertTrue(active.state.value.filesystemBrowser.nextPageRequest() != null)
            val initialPaths = active.state.value.filesystemBrowser.entries.map { it.path }.toSet()
            val match = requireNotNull(fixture.listFiles()?.firstOrNull { it.isFile && it.path !in initialPaths })
            val searchStart = metrics.now()
            composeRule.onNodeWithTag("storage-inline-search").performTextInput(match.name)
            waitFor(fixture.path, 1, true)
            composeRule.onNodeWithTag("storage-inline-search").performImeAction()
            assertEquals(listOf(match.path), active.state.value.filesystemBrowser.entries.map { it.path })
            metrics.elapsed("search_ns", searchStart)
            val scrollStart = metrics.now()
            revealEntry(match.path)
            metrics.elapsed("scroll_to_result_ns", scrollStart)
            composeRule.onNodeWithTag("storage-inline-clear").assertIsDisplayed().performClick()
            waitFor(fixture.path, 552, false)
            composeRule.onNodeWithTag("storage-inline-search").performTextInput("nested-folder")
            waitFor(fixture.path, 1, true)
            composeRule.onNodeWithTag("storage-inline-search").performImeAction()
            revealEntry(nested.path)
            val navigationStart = metrics.now()
            composeRule.onNodeWithTag("storage-entry:${nested.path}").assertIsDisplayed().performClick()
            waitFor(nested.path, 1, false)
            metrics.elapsed("navigation_ns", navigationStart)
            assertEquals(listOf("child.txt"), active.state.value.filesystemBrowser.entries.map { it.name })
            revealEntry(nested.resolve("child.txt").path)
            composeRule.onNodeWithTag("storage-picker-cancel").assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { !active.state.value.filesystemBrowser.open }
            metrics.finish()
        } finally {
            composeRule.runOnIdle {
                vm?.onEvent(BkxHomeEvent.CloseFilesystemBrowser)
                vm?.viewModelScope?.cancel()
                rootClient.release()
            }
            gateway.close()
            if (fixture.exists()) check(fixture.deleteRecursively())
            if (requests.exists()) check(requests.deleteRecursively())
        }
    }
}
