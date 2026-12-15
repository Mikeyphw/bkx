package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Rule
import org.junit.Test

class StorageSavedUiInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test fun starReflectsPublishedMembershipAndDisablesWhenUnverified() {
        val ref = StorageLocationRef(StorageLocationKind.Local, "/storage/emulated/0/Documents")
        val action = mutableStateOf(StorageFavoriteAction(ref, false, true))
        var taps = 0
        composeRule.setContent { MaterialTheme { StorageFavoriteToggle(action.value) { taps++ } } }
        composeRule.onNodeWithContentDescription("Add current folder to favorites").assertIsEnabled().performClick()
        composeRule.runOnIdle { check(taps == 1); action.value = StorageFavoriteAction(ref, true, true) }
        composeRule.onNodeWithContentDescription("Remove current folder from favorites").assertIsDisplayed()
        composeRule.runOnIdle { action.value = StorageFavoriteAction(null, false, false) }
        composeRule.onNodeWithTag("storage-current-favorite").assertIsNotEnabled()
    }

    @Test fun permissionRecoveryAndRecheckNeverOpenTheSavedLocation() {
        val ref = StorageLocationRef(StorageLocationKind.ProviderTree, "content://provider/tree/opaque")
        val state = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource, requestId = "recovery"))
        var opened = 0
        var checked = 0
        var reauthorized = 0
        composeRule.setContent { MaterialTheme {
            StorageSavedLocationRow(ref, state.value, true, false, onOpen = { opened++ }, onRemove = {},
                onCheckAgain = { checked++ }, onReauthorize = { reauthorized++ })
        } }
        composeRule.onNodeWithTag("storage-saved-open").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-saved-recheck").performClick()
        composeRule.onNodeWithTag("storage-saved-reauthorize").performClick()
        composeRule.runOnIdle {
            check(opened == 0 && checked == 1 && reauthorized == 1)
            state.value = state.value.copy(catalogRefreshing = true)
        }
        composeRule.onNodeWithTag("storage-saved-open").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-saved-reauthorize").assertDoesNotExist()
    }

    @Test fun unavailableSavedProviderStillAllowsManagementWithoutOpening() {
        val ref = StorageLocationRef(StorageLocationKind.ProviderTree, "content://provider/tree/opaque")
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource, requestId = "saved")
        var opens = 0
        var removals = 0
        composeRule.setContent { MaterialTheme {
            StorageSavedLocationRow(ref, state, true, false, onOpen = { opens++ }, onRemove = { removals++ }, onRepair = {})
        } }
        composeRule.onNodeWithTag("storage-saved-open").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-saved-actions").performClick()
        composeRule.onNodeWithText("Unpin").performClick()
        composeRule.runOnIdle { check(opens == 0 && removals == 1) }
    }
}
