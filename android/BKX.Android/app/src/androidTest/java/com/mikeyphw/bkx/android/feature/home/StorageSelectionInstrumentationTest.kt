package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StorageSelectionInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val root = "/storage/emulated/0/Download"
    private val a = FilesystemBrowserEntry("$root/a.txt", "a.txt", FilesystemEntryKind.File)
    private val b = FilesystemBrowserEntry("$root/b.txt", "b.txt", FilesystemEntryKind.File)
    private fun state() = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
        requestId = "selection-test", currentPath = root, listedPath = root, entries = listOf(a,b))
    @Test fun batchConfirmationIsExplicitAndRequestBound() {
        val model = mutableStateOf(state())
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(model.value, { events.add(it) }, backupDraft = BackupPlanDraft()) } }
        composeRule.onNodeWithTag("storage-batch-start").performClick()
        composeRule.onNodeWithTag("storage-picker-confirm-batch").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${a.path}").performClick().assertIsOn()
        composeRule.onNodeWithTag("storage-entry:${b.path}").performClick().assertIsOn()
        composeRule.onNodeWithTag("storage-picker-confirm-batch").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.SelectNativeBackupBatch(NativeBackupBatch("selection-test", root, true, listOf(a,b)))),
                events.filterIsInstance<BkxHomeEvent.SelectNativeBackupBatch>())
            assertEquals(emptyList<BkxHomeEvent.SelectFilesystemPath>(), events.filterIsInstance<BkxHomeEvent.SelectFilesystemPath>())
        }
    }
    @Test fun basketSurvivesDirectoryNavigationAndCanRemoveOffscreenItems() {
        val folder = FilesystemBrowserEntry("$root/sub", "sub", FilesystemEntryKind.Directory)
        val child = FilesystemBrowserEntry("${folder.path}/child.txt", "child.txt", FilesystemEntryKind.File)
        val model = mutableStateOf(state().copy(entries = listOf(folder,a,b)))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(model.value, { event ->
            events.add(event)
            if (event is BkxHomeEvent.NavigateFilesystem && event.path == folder.path) {
                model.value = state().copy(currentPath = folder.path, listedPath = folder.path, entries = listOf(child))
            }
        }, backupDraft = BackupPlanDraft()) } }
        composeRule.onNodeWithTag("storage-batch-start").performClick()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${a.path}").performClick().assertIsOn()
        composeRule.onNodeWithTag("storage-entry:${folder.path}").performClick()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${child.path}").performClick().assertIsOn()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(0)
        composeRule.onNodeWithTag("storage-basket-review").performClick()
        composeRule.onNodeWithTag("storage-basket-remove:${a.path}").performClick()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithTag("storage-picker-confirm-batch").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.SelectNativeBackupBatch(NativeBackupBatch("selection-test", folder.path, true, listOf(child)))),
                events.filterIsInstance<BkxHomeEvent.SelectNativeBackupBatch>())
        }
    }
    @Test fun folderCheckboxSelectsWithoutNavigatingAndBulkInvertsShownRows() {
        val folder = FilesystemBrowserEntry("$root/sub", "sub", FilesystemEntryKind.Directory)
        val model = state().copy(entries = listOf(folder,a,b))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(model, { events.add(it) }, backupDraft = BackupPlanDraft()) } }
        composeRule.onNodeWithTag("storage-batch-start").performClick()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-folder-check:${folder.path}", useUnmergedTree = true).performClick().assertIsOn()
        composeRule.runOnIdle { assertEquals(emptyList<BkxHomeEvent.NavigateFilesystem>(), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>()) }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(0)
        composeRule.onNodeWithTag("storage-batch-invert-visible").performClick()
        composeRule.onNodeWithTag("storage-picker-confirm-batch").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.SelectNativeBackupBatch(NativeBackupBatch("selection-test", root, true, listOf(a,b)))),
                events.filterIsInstance<BkxHomeEvent.SelectNativeBackupBatch>())
        }
    }
    @Test fun interruptedSelectionNeedsExplicitResumeAndFreshListing() {
        val draft = BackupPlanDraft()
        val old = PickerInterruptedSession("old-request", PickerRecoveryCodec.draftKey(draft.fingerprint()), System.currentTimeMillis(),
            root, listOf(PickerRecoveredSource(a.path, false, null, null)))
        val preferences = TestPickerPreferences(old)
        val model = mutableStateOf(state().copy(requestId = "new-request"))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(model.value, { event ->
            events.add(event)
            if (event is BkxHomeEvent.NavigateFilesystem) model.value = model.value.copy(listedPath = null, loading = true, entries = emptyList())
        }, backupDraft = draft, pickerPreferences = preferences) } }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(0)
        composeRule.onNodeWithTag("storage-resume-selection").assertIsEnabled()
        composeRule.runOnIdle { check(events.none { it is BkxHomeEvent.SelectNativeBackupBatch || it is BkxHomeEvent.NavigateFilesystem }) }
        composeRule.onNodeWithTag("storage-resume-selection").performClick()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithTag("storage-picker-confirm-batch").assertIsNotEnabled()
        composeRule.runOnIdle {
            check(preferences.interrupted()?.owner == "new-request")
            model.value = model.value.copy(listedPath = root, loading = false, entries = listOf(a,b))
        }
        composeRule.onNodeWithTag("storage-picker-confirm-batch").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.SelectNativeBackupBatch(NativeBackupBatch("new-request", root, true, listOf(a)))),
                events.filterIsInstance<BkxHomeEvent.SelectNativeBackupBatch>())
        }
    }

    @Test fun incompatibleInterruptedDraftCanBeDiscardedWithoutNavigation() {
        val draft = BackupPlanDraft()
        val old = PickerInterruptedSession("old-request", PickerRecoveryCodec.draftKey(draft.copy(archiveName = "old").fingerprint()),
            System.currentTimeMillis(), root, listOf(PickerRecoveredSource(a.path, false, null, null)))
        val preferences = TestPickerPreferences(old)
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(state().copy(requestId = "new-request"), { events.add(it) },
            backupDraft = draft, pickerPreferences = preferences) } }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(0)
        composeRule.onNodeWithTag("storage-resume-selection").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-discard-selection").performClick()
        composeRule.onNodeWithTag("storage-batch-start").assertIsEnabled()
        composeRule.runOnIdle { check(preferences.interrupted() == null); check(events.none { it is BkxHomeEvent.NavigateFilesystem || it is BkxHomeEvent.SelectNativeBackupBatch }) }
    }

    private class TestPickerPreferences(private var record: PickerInterruptedSession?) : PickerPreferenceStore {
        override fun showHidden() = true
        override fun setShowHidden(value: Boolean) = Unit
        override fun display(target: String) = PickerDisplayPreferences()
        override fun setDisplay(target: String, value: PickerDisplayPreferences) = Unit
        override fun interrupted() = record
        override fun saveInterrupted(value: PickerInterruptedSession, expectedOwner: String?): Boolean {
            if (!PickerRecoveryCodec.canSave(record?.owner, value.owner, expectedOwner)) return false
            record = value
            return true
        }
        override fun clearInterrupted(owner: String) { if (record?.owner == owner) record = null }
    }
}
