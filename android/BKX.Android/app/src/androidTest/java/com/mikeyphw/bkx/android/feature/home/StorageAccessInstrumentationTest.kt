package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test

class StorageAccessInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    @Test fun detailsDoNotSurviveChangedObservation() {
        val access = mutableStateOf(StorageAccessPresentation("Device filesystem", StorageAccessStatus.ObservedListing, "File access checked separately."))
        composeRule.setContent { MaterialTheme { StorageAccessIndicator(access.value) } }
        composeRule.onNodeWithText("Folder listed").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-access-explanation").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-access-details").performClick()
        composeRule.onNodeWithTag("storage-access-explanation").assertIsDisplayed()
        composeRule.runOnIdle { access.value = StorageAccessPresentation("Device filesystem", StorageAccessStatus.Checking, "Wait for current observations.") }
        composeRule.onNodeWithText("Checking access").assertIsDisplayed()
        composeRule.onNodeWithText("Folder listed").assertDoesNotExist()
        composeRule.onNodeWithTag("storage-access-explanation").assertDoesNotExist()
    }
}
