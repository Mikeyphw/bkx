package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StoragePickerLocationInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test fun unavailableRowNeverNavigates() {
        val path = "/storage/ABCD-1234"
        val choice = StoragePickerChoice("USB", StorageEndpoint.RemovableVolume(path, "abcd"), path, "Not mounted")
        var opens = 0
        composeRule.setContent {
            MaterialTheme {
                StorageCatalogLocationRow(StorageLocationItem(choice, StorageLocationSection.Unavailable, "USB", null, false, false, listOf("Not mounted")), { opens++ }, null, false, false)
            }
        }
        composeRule.onNodeWithTag("storage-location-choice:$path").assertIsDisplayed().assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(0, opens) }
    }

    @Test fun selectingDiscoveredLocationEmitsExactNavigation() {
        val path = "/storage/emulated/0"
        val catalog = listOf(StorageCatalogEntry("Internal storage", StorageCapabilityReport(StorageEndpoint.NativePath(path))))
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = "", requestId = "stgui03-location-fixture", storageCatalog = catalog)
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(state, { events.add(it) }) } }
        composeRule.onNodeWithTag("storage-location-header").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-location-refresh").performClick()
        composeRule.onNodeWithTag("storage-location-choice:$path").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(BkxHomeEvent.NavigateFilesystem(path)), events.filterIsInstance<BkxHomeEvent.NavigateFilesystem>())
            assertEquals(listOf(BkxHomeEvent.RefreshStorageVolumes(state.requestId)), events.filterIsInstance<BkxHomeEvent.RefreshStorageVolumes>())
        }
    }
}
