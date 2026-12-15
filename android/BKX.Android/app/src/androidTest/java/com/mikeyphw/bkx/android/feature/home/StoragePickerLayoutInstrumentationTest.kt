package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.size
import com.mikeyphw.bkx.android.app.ui.theme.BkxTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.core.files.StorageNavigationHistory
import com.mikeyphw.bkx.android.core.files.StorageLocationRef
import com.mikeyphw.bkx.android.core.files.StorageLocationKind
import com.mikeyphw.bkx.android.core.files.StorageHistoryRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Controlled layout fixture and shared picker integration. No permissions, mounts, or backup execution. */
class StoragePickerLayoutInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test fun compactPanesAndConfirmationDoNotCompeteForSpace() {
        var confirmations = 0
        var cancellations = 0
        composeRule.setContent {
            BkxTheme {
                Box(Modifier.size(320.dp, 480.dp)) {
                    var locations by remember { mutableStateOf(false) }
                    StoragePickerLayout(
                        title = "Choose source",
                        locationsRequested = locations,
                        onToggleLocations = { locations = !locations },
                        onCancel = { cancellations++ },
                        allowFolderSelection = true,
                        canUseFolder = true,
                        onUseFolder = { confirmations++ },
                        currentFolderLabel = "/storage/emulated/0",
                        locations = { Text("Location options", Modifier.testTag("fixture-locations")) },
                        browser = { Text("Directory entries", Modifier.testTag("fixture-browser")) },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("storage-picker-header").assertIsDisplayed()
        composeRule.onNodeWithTag("fixture-browser").assertIsDisplayed()
        composeRule.onNodeWithTag("fixture-locations").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsEnabled()
        composeRule.onNodeWithTag("storage-picker-confirmation-path").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-switch-pane").performClick()
        composeRule.onNodeWithTag("fixture-locations").assertIsDisplayed()
        composeRule.onNodeWithTag("fixture-browser").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-confirmation-path").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-footer").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-switch-pane").performClick()
        composeRule.onNodeWithTag("fixture-browser").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").performClick()
        composeRule.onNodeWithTag("storage-picker-cancel").performClick()
        composeRule.runOnIdle {
            assertEquals(1, confirmations)
            assertEquals(1, cancellations)
        }
    }

    @Test fun narrowLargeTextKeepsConfirmationAndCancelReachable() {
        var confirmations = 0
        var cancellations = 0
        var safeHeight = 0f
        composeRule.setContent {
            BkxTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.5f)) {
                    // Consume real insets outside the controlled fixture, rather than subtracting
                    // the system bars again from a nominal 480dp content height.
                    BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val height = minOf(maxHeight, 480.dp)
                        SideEffect { safeHeight = height.value }
                        Box(Modifier.size(320.dp, height)) {
                            StoragePickerLayout(
                                title = "Choose destination", locationsRequested = false,
                                onToggleLocations = {}, onCancel = { cancellations++ }, allowFolderSelection = true,
                                canUseFolder = true, onUseFolder = { confirmations++ }, currentFolderLabel = "/storage/emulated/0/Long folder name",
                                locations = {}, browser = { Text("Files", Modifier.testTag("fixture-browser")) },
                            )
                        }
                    }
                }
            }
        }
        val height = composeRule.runOnIdle { safeHeight }
        val landscape = composeRule.activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (!landscape) check(height >= 479f) { "Tall narrow fixture did not receive its safe content height: $height" }
        else check(height in 210f..390f) { "Unexpected landscape safe content height: $height" }
        if (height >= 410f) composeRule.onNodeWithTag("storage-picker-stacked-actions").assertIsDisplayed()
        else composeRule.onNodeWithTag("storage-picker-stacked-actions").assertDoesNotExist()
        composeRule.onNodeWithTag("fixture-browser").assertIsDisplayed()
        if (height >= 330f) composeRule.onNodeWithContentDescription("Selected folder: /storage/emulated/0/Long folder name").assertIsDisplayed()
        else composeRule.onNodeWithTag("storage-picker-confirmation-path").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("storage-picker-cancel").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, confirmations); assertEquals(1, cancellations) }
    }

    @Test fun shortViewportHidesPathButKeepsFolderAction() {
        composeRule.setContent {
            BkxTheme {
                Box(Modifier.size(320.dp, 210.dp)) {
                    StoragePickerLayout(
                        title = "Choose source", locationsRequested = false,
                        onToggleLocations = {}, onCancel = {}, allowFolderSelection = true,
                        canUseFolder = true, onUseFolder = {}, currentFolderLabel = "/storage/emulated/0",
                        locations = {}, browser = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("storage-picker-confirmation-path").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsEnabled().assertIsDisplayed()
    }

    @Test fun sharedPickerPreservesExactFolderAndRejectsStaleListing() {
        val root = "/storage/emulated/0"
        val initial = FilesystemBrowserUiState(
            open = true,
            target = FilesystemSelectionTarget.BackupSource,
            currentPath = root,
            listedPath = root,
            entries = listOf(FilesystemBrowserEntry("$root/Documents", "Documents", FilesystemEntryKind.Directory)),
            requestId = "stgui01-fixture",
        )
        val model = mutableStateOf(initial)
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent {
            BkxTheme { FilesystemBrowserDialog(model.value, { events.add(it) }) }
        }
        composeRule.onNodeWithTag("storage-picker-screen").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-directory-list").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.SelectFilesystemPath(root, true)), events.filterIsInstance<BkxHomeEvent.SelectFilesystemPath>())
            model.value = initial.copy(currentPath = "$root/Documents", loading = true)
        }
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(1, events.filterIsInstance<BkxHomeEvent.SelectFilesystemPath>().size)
            model.value = initial.copy(target = FilesystemSelectionTarget.Archive)
        }
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-cancel").performClick()
        composeRule.runOnIdle { assertEquals(1, events.count { it == BkxHomeEvent.CloseFilesystemBrowser }) }
    }

    @Test fun persistentNavigationAndManualPathUseExistingEvents() {
        val root = "/storage/emulated/0"
        val folder = "$root/Documents/Taxes"
        val model = mutableStateOf(FilesystemBrowserUiState(
            open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = folder, listedPath = folder, requestId = "stgui02-fixture",
            entries = (1..60).map { FilesystemBrowserEntry("$folder/Folder$it", "Folder$it", FilesystemEntryKind.Directory) },
        ))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { BkxTheme { FilesystemBrowserDialog(model.value, { events.add(it) }) } }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(45)
        composeRule.onNodeWithTag("storage-picker-navigation").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-up").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(BkxHomeEvent.NavigateFilesystem("$root/Documents"), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>().last()) }
        composeRule.onNodeWithTag("storage-picker-breadcrumbs").performScrollToIndex(0)
        composeRule.onNodeWithTag("storage-picker-crumb-0").performClick()
        composeRule.runOnIdle { assertEquals(BkxHomeEvent.NavigateFilesystem(root), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>().last()) }
        composeRule.onNodeWithTag("storage-picker-enter-path").performClick()
        composeRule.onNodeWithTag("storage-picker-manual-path").performTextReplacement("../invalid")
        composeRule.onNodeWithTag("storage-picker-open-path").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-picker-manual-path").performTextReplacement("$root/Download")
        composeRule.onNodeWithTag("storage-picker-open-path").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(BkxHomeEvent.NavigateFilesystem("$root/Download"), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>().last())
            model.value = model.value.copy(currentPath = root, listedPath = root, entries = emptyList())
        }
        composeRule.onNodeWithTag("storage-picker-up").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithText("Hide dotfiles").performClick()
        composeRule.runOnIdle { assertEquals(1, events.count { it == BkxHomeEvent.ToggleFilesystemHidden }) }
    }


    @Test fun shortNavigationKeepsPathActionInOverflow() {
        var pathActions = 0
        var navigationPath: String? = null
        val root = "/storage/emulated/0"
        composeRule.setContent {
            BkxTheme {
                Box(Modifier.size(320.dp, 160.dp)) {
                    StoragePickerNavigationBar(
                        navigation = StoragePickerNavigation(listOf(StorageBreadcrumb("Internal storage", root), StorageBreadcrumb("Docs", "$root/Docs"))),
                        currentPath = "$root/Docs", showHidden = true, refreshing = false,
                        onNavigate = { navigationPath = it }, onEnterPath = { pathActions++ },
                        onToggleHidden = {}, onRefreshLocations = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("storage-picker-current-crumb").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-up").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("storage-picker-enter-path").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-picker-enter-path").performClick()
        composeRule.runOnIdle {
            assertEquals(root, navigationPath)
            assertEquals(1, pathActions)
        }
    }

    @Test fun historyOverflowAndAncestorNavigationAreIndependent() {
        val root = "/storage/emulated/0"
        var back = 0
        var forward = 0
        var history = 0
        var navigated = ""
        composeRule.setContent {
            BkxTheme {
                Box(Modifier.size(320.dp, 160.dp)) {
                    StoragePickerNavigationBar(
                        navigation = StoragePickerNavigation(listOf(StorageBreadcrumb("Internal storage", root),
                            StorageBreadcrumb("Docs", "$root/Docs"), StorageBreadcrumb("Child", "$root/Docs/Child"))),
                        currentPath = "$root/Docs/Child", showHidden = true, refreshing = false,
                        onNavigate = { navigated = it }, onEnterPath = {}, onToggleHidden = {}, onRefreshLocations = {},
                        onBack = { back++ }, onForward = { forward++ }, onOpenHistory = { history++ },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-history-menu-back").performClick()
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-history-menu-forward").performClick()
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-history-menu-open").performClick()
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-ancestors-menu-open").performClick()
        composeRule.onNodeWithTag("storage-picker-ancestor-0").performClick()
        composeRule.runOnIdle {
            assertEquals(1, back); assertEquals(1, forward); assertEquals(1, history); assertEquals(root, navigated)
        }
    }

    @Test fun historyJumpDispatchesRequestBoundReference() {
        val root = "/storage/emulated/0"
        val a = StorageLocationRef(StorageLocationKind.Local, "$root/A")
        val b = StorageLocationRef(StorageLocationKind.Local, "$root/B")
        val history = StorageNavigationHistory().record(a).record(b)
        val browser = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            requestId = "history-picker", currentPath = b.identity, listedPath = b.identity, navigationHistory = history)
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { BkxTheme { FilesystemBrowserDialog(browser, { events.add(it) }) } }
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-history-menu-open").performClick()
        composeRule.onNodeWithTag("storage-history-entry-0").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.NavigateFilesystemHistory(StorageHistoryRequest("history-picker", 0, a))),
                events.filterIsInstance<BkxHomeEvent.NavigateFilesystemHistory>())
        }
    }

}
