package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Rule
import org.junit.Test

class StorageListingStatusInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    @Test fun statusPanelExposesOnlyExplicitRecoveryAction() {
        val phase = mutableStateOf(StorageListingPhase.Loading)
        val actions = mutableListOf<StorageListingAction>()
        composeRule.setContent { MaterialTheme { StorageListingStatusPanel(StorageListingStatus(phase.value), { actions.add(it) }) } }
        composeRule.onNodeWithTag("storage-listing-phase:Loading").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-listing-action:RetryListing").assertDoesNotExist()
        composeRule.runOnIdle { phase.value = StorageListingPhase.VolumeUnavailable }
        composeRule.onNodeWithTag("storage-listing-action:RefreshLocations").performClick()
        composeRule.runOnIdle { check(actions == listOf(StorageListingAction.RefreshLocations)) }
        composeRule.onNodeWithTag("storage-listing-action:RetryListing").assertDoesNotExist()
        composeRule.runOnIdle { phase.value = StorageListingPhase.FilteredEmpty }
        composeRule.onNodeWithTag("storage-listing-action:ClearFilter").performClick()
        composeRule.runOnIdle { check(actions.last() == StorageListingAction.ClearFilter) }
    }
    @Test fun failedListingHidesRowsAndDisablesConfirmation() {
        val root = "/storage/emulated/0/Download"
        val row = FilesystemBrowserEntry("$root/a.zip", "a.zip", FilesystemEntryKind.File)
        val state = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "listing-status", entries = listOf(row)))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(state.value, { events.add(it) }) } }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${row.path}").assertIsDisplayed()
        composeRule.runOnIdle { state.value = state.value.copy(error = "Could not read folder", listedPath = null) }
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-entry:${row.path}").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(1)
        composeRule.onNodeWithTag("storage-listing-action:RetryListing").performClick()
        composeRule.runOnIdle { check(events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>() == listOf(BkxHomeEvent.NavigateFilesystem(root))) }
    }
}
