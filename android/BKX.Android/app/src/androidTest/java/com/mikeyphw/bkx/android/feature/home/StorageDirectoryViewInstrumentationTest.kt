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

    @Test fun advancedFiltersAreExplicitAndRejectWildcard() {
        var applied: StorageViewOptions? = null
        composeRule.setContent { MaterialTheme { StorageDirectoryViewDialog(StorageViewOptions(), {}, { applied = it }) } }
        composeRule.onNodeWithTag("storage-extension-filter").performScrollTo().performTextInput("*.zip")
        composeRule.onNodeWithTag("storage-view-apply").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-advanced-clear").performScrollTo().performClick()
        composeRule.onNodeWithTag("storage-extension-filter").performScrollTo().performTextInput("zip, tar.gz")
        composeRule.onNodeWithTag("storage-size-filter").performScrollTo().performClick()
        composeRule.onNodeWithText("Below 1 MiB").performClick()
        composeRule.runOnIdle { check(applied == null) }
        composeRule.onNodeWithTag("storage-view-apply").performClick()
        composeRule.runOnIdle {
            val filters = requireNotNull(applied).advanced
            check(filters.extensions == "zip, tar.gz" && filters.size == StorageSizeFilter.Small)
        }
    }

    @Test fun inlineSearchFiltersAndClearsWithoutPageRequest() {
        val root = "/storage/emulated/0"
        val rows = listOf(FilesystemBrowserEntry("$root/needle.zip", "needle.zip", FilesystemEntryKind.File),
            FilesystemBrowserEntry("$root/other.txt", "other.txt", FilesystemEntryKind.File))
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "inline", entries = rows)
        val pages = mutableListOf<FilesystemPageRequest>()
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(state, { if (it is BkxHomeEvent.LoadFilesystemPage) pages.add(it.page) }) } }
        composeRule.onNodeWithTag("storage-inline-search").performTextInput("needle")
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-view-summary")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${rows[0].path}").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-inline-clear").performClick()
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(3)
        composeRule.onNodeWithTag("storage-entry:${rows[1].path}").assertIsDisplayed()
        composeRule.runOnIdle { check(pages.isEmpty()) }
    }

    @Test fun fullDirectorySearchCancelsAndRetriesPausedPage() {
        val root = "/storage/emulated/0"
        fun row(name: String) = FilesystemBrowserEntry("$root/$name", name, FilesystemEntryKind.File)
        val first = (0 until 500).map { row("part-$it") }
        val second = (500 until 1000).map { row("part-$it") }
        val match = row("needle.zip")
        val model = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "full-search", entries = first,
            nextOffset = 500, listingTotal = 1001, listingRevision = 1, listingSnapshotId = "test-snapshot"))
        val pages = mutableListOf<FilesystemPageRequest>()
        composeRule.setContent { MaterialTheme {
            FilesystemBrowserDialog(model.value, { event ->
                if (event is BkxHomeEvent.LoadFilesystemPage) {
                    check(event.page == model.value.nextPageRequest())
                    pages.add(event.page)
                    model.value = model.value.copy(loading = true, listedPath = null, nextOffset = null, loadingPage = event.page)
                } else if (event is BkxHomeEvent.PauseFilesystemPage) {
                    FilesystemPaginationPolicy.pauseContinuation(model.value, event.page, model.value.listingRevision + 1)?.let { model.value = it }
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
            check(model.value.nextOffset == 500 && model.value.entries == first && !model.value.loading)
        }
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-resume-scan")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle { check(pages.map { it.offset } == listOf(500)) }
        composeRule.onNodeWithTag("storage-resume-scan").performClick()
        composeRule.runOnIdle {
            check(pages.map { it.offset } == listOf(500, 500))
            model.value = model.value.copy(entries = first + second, loading = false, listedPath = root,
                nextOffset = 1000, listingRevision = 3, loadingPage = null)
        }
        composeRule.runOnIdle {
            check(pages.map { it.offset } == listOf(500, 500, 1000))
            model.value = model.value.copy(entries = first + second + match, loading = false,
                listedPath = root, nextOffset = null, listingRevision = 4, loadingPage = null)
        }
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-view-summary")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${match.path}").assertIsDisplayed()
        composeRule.runOnIdle { check(pages.size == 3) }
    }
}
