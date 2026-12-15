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

    @Test fun inlineSearchFiltersAndClearsWithoutUiPageRequest() {
        val root = "/storage/emulated/0"
        val rows = listOf(FilesystemBrowserEntry("$root/needle.zip", "needle.zip", FilesystemEntryKind.File),
            FilesystemBrowserEntry("$root/other.txt", "other.txt", FilesystemEntryKind.File))
        val model = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "inline", entries = rows, listingSnapshotId = "initial", listingTotal = rows.size))
        val projections = mutableListOf<String>()
        val pages = mutableListOf<FilesystemPageRequest>()
        // Presentation fixture: the real legacy disk index is exercised in LegacyDirectoryProjectionTest.
        composeRule.setContent { MaterialTheme { FilesystemBrowserDialog(model.value, { event ->
            when (event) {
                is BkxHomeEvent.LoadFilesystemPage -> pages.add(event.page)
                is BkxHomeEvent.SetFilesystemProjection -> {
                    check(event.requestId == model.value.requestId && event.path == root)
                    projections.add(event.projection)
                    val criteria = event.criteria
                    val filtered = if (event.projection.isEmpty()) rows else rows.filter(requireNotNull(criteria)::matches)
                    model.value = model.value.copy(entries = filtered, listingTotal = filtered.size,
                        listingProjection = event.projection, localProjectionCriteria = criteria.takeIf { event.projection.isNotEmpty() },
                        localProjectionComplete = event.projection.isNotEmpty(), listingRevision = model.value.listingRevision + 1)
                }
                else -> Unit
            }
        }) } }
        composeRule.onNodeWithTag("storage-inline-search").performTextInput("needle")
        composeRule.waitUntil(timeoutMillis = 5000) { model.value.localProjectionComplete && model.value.entries.size == 1 }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${rows[0].path}").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-inline-clear").performClick()
        composeRule.waitUntil(timeoutMillis = 5000) { model.value.listingProjection.isEmpty() && model.value.entries.size == 2 }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(3)
        composeRule.onNodeWithTag("storage-entry:${rows[1].path}").assertIsDisplayed()
        composeRule.runOnIdle { check(pages.isEmpty() && projections.size == 2) }
    }

    @Test fun fullDirectorySearchCancelsAndRestartsProjection() {
        val root = "/storage/emulated/0"
        fun row(name: String) = FilesystemBrowserEntry("$root/$name", name, FilesystemEntryKind.File)
        val first = (0 until 500).map { row("part-$it") }
        val match = row("needle.zip")
        val model = mutableStateOf(FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            currentPath = root, listedPath = root, requestId = "full-search", entries = first,
            nextOffset = 500, listingTotal = 1001, listingRevision = 1, listingSnapshotId = "test-snapshot"))
        val events = mutableListOf<BkxHomeEvent>()
        composeRule.setContent { MaterialTheme {
            FilesystemBrowserDialog(model.value, { event ->
                when (event) {
                    is BkxHomeEvent.SetFilesystemProjection -> {
                        check(event.requestId == model.value.requestId && event.path == root && event.criteria?.matches(match) == true)
                        events.add(event)
                        model.value = model.value.copy(entries = emptyList(), loading = true, listedPath = null,
                            nextOffset = null, listingProjection = event.projection, localProjectionCriteria = event.criteria,
                            localProjectionComplete = false, projectionLoading = true, listingSnapshotId = "scan-1")
                    }
                    is BkxHomeEvent.PauseFilesystemProjection -> {
                        events.add(event)
                        model.value = requireNotNull(FilesystemPaginationPolicy.pauseProjection(model.value, event.requestId, event.snapshotId, 2))
                    }
                    is BkxHomeEvent.ResumeFilesystemProjection -> {
                        check(event.requestId == "full-search" && event.snapshotId == "scan-1")
                        events.add(event)
                        model.value = model.value.copy(loading = true, projectionPaused = false, projectionLoading = true, listingSnapshotId = "scan-2")
                    }
                    else -> Unit
                }
            })
        } }
        composeRule.onNodeWithTag("storage-inline-search").performTextInput("needle")
        composeRule.waitUntil(timeoutMillis = 5000) { model.value.projectionLoading }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(1)
        composeRule.onNodeWithTag("storage-full-projection").assertIsDisplayed()
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-pause-projection").performClick()
        composeRule.runOnIdle { check(model.value.projectionPaused && model.value.entries.isEmpty() && !model.value.loading) }
        composeRule.onNodeWithTag("storage-picker-confirm-folder").assertIsNotEnabled()
        composeRule.onNodeWithTag("storage-resume-projection").performClick()
        composeRule.runOnIdle {
            check(events.size == 3 && model.value.listingSnapshotId == "scan-2")
            model.value = model.value.copy(entries = listOf(match), loading = false, listedPath = root,
                nextOffset = null, listingTotal = 1, listingRevision = 3, projectionLoading = false, localProjectionComplete = true)
        }
        composeRule.waitUntil(timeoutMillis = 5000) { composeRule.onAllNodes(hasTestTag("storage-view-summary")).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("storage-picker-directory-list").performScrollToIndex(2)
        composeRule.onNodeWithTag("storage-entry:${match.path}").assertIsDisplayed()
    }
}
