package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import com.mikeyphw.bkx.android.app.ui.theme.BkxTheme
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StorageDirectoryRowInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val root = "/storage/emulated/0"
    private val folder = FilesystemBrowserEntry("$root/Docs", "Docs", FilesystemEntryKind.Directory)
    private val file = FilesystemBrowserEntry("$root/backup.tar.zst", "backup.tar.zst", FilesystemEntryKind.File, 1024)
    private val link = FilesystemBrowserEntry("$root/link", "link", FilesystemEntryKind.Symlink)
    private fun state() = FilesystemBrowserUiState(open = true, currentPath = root, listedPath = root,
        target = FilesystemSelectionTarget.BackupSource, requestId = "stgui04-fixture", entries = listOf(folder, file, link))

    @Test fun oneActionPerRowAndDisabledKinds() {
        val model = mutableStateOf(state())
        val opened = mutableListOf<String>()
        val chosen = mutableListOf<String>()
        composeRule.setContent { BkxTheme { Column(Modifier.width(280.dp)) {
            for (entry in model.value.entries) StorageDirectoryEntryRow(entry, model.value, { opened.add(it) }, { chosen.add(it) })
        } } }
        composeRule.onNodeWithTag("storage-entry:${folder.path}").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithTag("storage-entry:${file.path}").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithTag("storage-entry:${link.path}").assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(listOf(folder.path), opened)
            assertEquals(listOf(file.path), chosen)
            model.value = model.value.copy(target = FilesystemSelectionTarget.BackupDestination)
        }
        composeRule.onNodeWithTag("storage-entry:${file.path}").assertIsNotEnabled()
        composeRule.runOnIdle { model.value = model.value.copy(volumeVerificationPending = true) }
        composeRule.onNodeWithTag("storage-entry:${folder.path}").assertIsNotEnabled()
    }

    @Test fun gridFolderCheckboxIsIndependentOfNavigationAndFileToggle() {
        val opened = mutableListOf<String>()
        val chosen = mutableListOf<String>()
        val toggled = mutableListOf<String>()
        val selected = mutableStateOf(emptySet<String>())
        composeRule.setContent { BkxTheme { Column(Modifier.width(220.dp)) {
            for (entry in listOf(folder, file)) StorageDirectoryEntryRow(entry, state(), { opened.add(it) }, { chosen.add(it) },
                batchMode = true, batchEligible = true, checked = entry.path in selected.value,
                onToggle = { toggled.add(entry.path); selected.value = selected.value + entry.path }, layout = StorageLayout.Grid)
        } } }
        composeRule.onNodeWithTag("storage-folder-check:${folder.path}", useUnmergedTree = true).performClick()
        composeRule.runOnIdle { assertEquals(listOf(folder.path), toggled); check(opened.isEmpty()) }
        composeRule.onNodeWithTag("storage-entry:${folder.path}").performClick()
        composeRule.onNodeWithTag("storage-entry:${file.path}").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(folder.path), opened)
            assertEquals(listOf(folder.path, file.path), toggled)
            check(chosen.isEmpty())
        }
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun hardwareKeyTraversalAndActivation() {
        val opened = mutableListOf<String>()
        val chosen = mutableListOf<String>()
        composeRule.setContent { BkxTheme { Column(Modifier.width(280.dp)) {
            for (entry in listOf(folder, link, file)) StorageDirectoryEntryRow(entry, state(), { opened.add(it) }, { chosen.add(it) })
        } } }
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
        instrumentation.waitForIdleSync()
        composeRule.runOnIdle { check(!composeRule.activity.window.decorView.isInTouchMode) { "Keyboard input mode not established" } }
        val first = composeRule.onNodeWithTag("storage-entry:${folder.path}")
        first.performSemanticsAction(SemanticsActions.RequestFocus)
        first.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        first.performKeyInput { pressKey(Key.Tab) }
        val next = composeRule.onNodeWithTag("storage-entry:${file.path}")
        next.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        composeRule.runOnIdle {
            assertEquals(listOf(folder.path), opened)
            assertEquals(listOf(file.path), chosen)
        }
    }

    @Test fun largeGridStillRejectsUnavailableEntries() {
        val model = mutableStateOf(state())
        val events = mutableListOf<String>()
        composeRule.setContent { BkxTheme { Column(Modifier.width(220.dp)) {
            StorageDirectoryEntryRow(link, model.value, { events.add(it) }, { events.add(it) },
                layout = StorageLayout.LargeGrid, showMetadata = false)
        } } }
        composeRule.onNodeWithTag("storage-entry:${link.path}").assertIsNotEnabled()
        composeRule.runOnIdle { check(events.isEmpty()) }
    }

    @Test fun sharedPickerEmitsExistingExactEvents() {
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { BkxTheme { FilesystemBrowserDialog(state(), { events.add(it) }) } }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${folder.path}").performClick()
        composeRule.onNodeWithTag("storage-entry:${file.path}").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.NavigateFilesystem(folder.path)), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>())
            assertEquals(listOf(BkxHomeEvent.SelectFilesystemPath(file.path, false)), events.filterIsInstance<BkxHomeEvent.SelectFilesystemPath>())
        }
    }
}
