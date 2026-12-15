package com.mikeyphw.bkx.android.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.hasTestTag
import com.mikeyphw.bkx.android.app.BkxHomeEvent
import com.mikeyphw.bkx.android.core.files.*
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
    @Test fun presentationOptionsApplyWithoutChangingListingOptions() {
        val options = StorageViewOptions(query = "needle", sort = StorageSort.Name)
        var applied: StorageViewOptions? = null
        composeRule.setContent { MaterialTheme { StorageDirectoryViewDialog(options, {}, { applied = it }) } }
        // The preference controls may be below the fold on compact devices.
        composeRule.onNodeWithTag("storage-layout-choice").performScrollTo().performClick()
        composeRule.onNodeWithText("Large grid").performClick()
        composeRule.onNodeWithTag("storage-thumbnails-toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("storage-metadata-toggle").performScrollTo().performClick()
        composeRule.runOnIdle { check(applied == null) }
        composeRule.onNodeWithTag("storage-view-apply").performClick()
        composeRule.runOnIdle {
            val result = requireNotNull(applied)
            check(result.layout == StorageLayout.LargeGrid && result.thumbnails && !result.metadata)
            check(result.listingOptions() == options)
        }
    }

    @Test fun fullDirectorySearchPausesAndResumesBetweenPages() {
        val root = "/storage/emulated/0"
        fun row(name: String) = FilesystemBrowserEntry("$root/$name", name, FilesystemEntryKind.File)
        val first = (0 until 500).map { row("part-$it") }
        val second = (500 until 1000).map { row("part-$it") }
        val match = row("needle.zip")
        val model = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "full-search", entries = first,
            nextOffset = 500, listingTotal = 1001, listingRevision = 1))
        val pages = mutableListOf<FilesystemPageRequest>()
        composeRule.setContent { MaterialTheme {
            FilesystemBrowserDialog(model.value, { event ->
                if (event is BkxHomeEvent.LoadFilesystemPage) {
                    check(event.page == model.value.nextPageRequest())
                    pages.add(event.page)
                    model.value = model.value.copy(loading = true, listedPath = null, nextOffset = null)
                }
            })
        } }
        composeRule.onNodeWithTag("storage-picker-more").performClick()
        composeRule.onNodeWithTag("storage-view-options").performClick()
        composeRule.onNodeWithTag("storage-search-query").performTextInput("needle")
        composeRule.onNodeWithTag("storage-view-apply").performClick()
        composeRule.runOnIdle { check(pages.map { it.offset } == listOf(500)) }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(1)
        composeRule.onNodeWithTag("storage-full-scan").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-pause-scan").performClick()
        composeRule.runOnIdle {
            model.value = model.value.copy(entries = first + second, loading = false, listedPath = root,
                nextOffset = 1000, listingRevision = 2)
        }
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-resume-scan")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle { check(pages.map { it.offset } == listOf(500)) }
        composeRule.onNodeWithTag("storage-resume-scan").performClick()
        composeRule.runOnIdle {
            check(pages.map { it.offset } == listOf(500, 1000))
            model.value = model.value.copy(entries = first + second + match, loading = false,
                listedPath = root, nextOffset = null, listingRevision = 3)
        }
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-view-summary")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${match.path}").assertIsDisplayed()
        composeRule.runOnIdle { check(pages.size == 2) }
    }
}
