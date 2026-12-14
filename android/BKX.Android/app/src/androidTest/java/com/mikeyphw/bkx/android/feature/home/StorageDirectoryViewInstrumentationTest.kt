package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test

class StorageDirectoryViewInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    @Test fun searchAndSortApplyExplicitly() {
        var applied: StorageViewOptions? = null
        composeRule.setContent { MaterialTheme { StorageDirectoryViewDialog(StorageViewOptions(), {}, { applied = it }) } }
        composeRule.onNodeWithTag("storage-search-query").performTextInput("ZIP")
        composeRule.onNodeWithTag("storage-sort-choice").performClick()
        composeRule.onNodeWithText("Name").performClick()
        composeRule.runOnIdle { check(applied == null) }
        composeRule.onNodeWithTag("storage-view-apply").performClick()
        composeRule.runOnIdle { check(applied?.query == "ZIP" && applied?.sort == StorageSort.Name) }
    }
}
