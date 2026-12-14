package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StorageExternalAppInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val doc = ExternalPickerHandler("example.files", "example.files.Document", "Document activity", ExternalPickerAction.OpenDocument)
    private val imp = ExternalPickerHandler("example.files", "example.files.Import", "Import activity", ExternalPickerAction.GetContent)

    @Test fun multipleActionsRequireExplicitRoute() {
        val expanded = mutableStateOf(false)
        val launched = mutableListOf<ExternalPickerHandler>()
        composeRule.setContent { MaterialTheme {
            StorageExternalAppRow(StorageExternalAppItem(StorageExternalApp(doc.packageName, "Example Files", listOf(doc, imp))),
                expanded.value, true, FilesystemSelectionTarget.BackupSource, { expanded.value = !expanded.value }, { launched.add(it) })
        } }
        composeRule.onNodeWithText("Example Files").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-external-route:example.files:GetContent").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-external-app:example.files").performClick()
        composeRule.runOnIdle { assertEquals(emptyList<ExternalPickerHandler>(), launched) }
        composeRule.onNodeWithTag("storage-external-route:example.files:GetContent").performClick()
        composeRule.runOnIdle { assertEquals(listOf(imp), launched) }
    }

    @Test fun directRouteAndBusyGuard() {
        val enabled = mutableStateOf(false)
        val launched = mutableListOf<ExternalPickerHandler>()
        composeRule.setContent { MaterialTheme {
            StorageExternalAppRow(StorageExternalAppItem(StorageExternalApp(doc.packageName, "Example Files", listOf(doc))),
                false, enabled.value, FilesystemSelectionTarget.BackupSource, {}, { launched.add(it) })
        } }
        composeRule.onNodeWithTag("storage-external-app:example.files").assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(emptyList<ExternalPickerHandler>(), launched); enabled.value = true }
        composeRule.onNodeWithTag("storage-external-app:example.files").performClick()
        composeRule.runOnIdle { assertEquals(listOf(doc), launched) }
    }
}
