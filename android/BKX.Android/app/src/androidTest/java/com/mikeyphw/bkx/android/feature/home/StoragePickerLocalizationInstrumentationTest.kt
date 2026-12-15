package com.mikeyphw.bkx.android.feature.home

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.R
import com.mikeyphw.bkx.android.core.files.*
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StoragePickerLocalizationInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test fun androidPortugueseResourcesKeepOpaqueIdentityAndPluralForms() {
        val locale = Locale("pt", "BR")
        val activity = composeRule.activity
        val config = Configuration(activity.resources.configuration).apply { setLocale(locale) }
        val copy = StorageText(activity.createConfigurationContext(config), locale)
        assertEquals("Escolher origem do backup", copy.fixed("Choose backup source"))
        assertEquals("Adicionar 1 origem", copy.quantity(R.plurals.bkx_picker_plural_add_sources, 1))
        assertEquals("Adicionar 2 origens", copy.quantity(R.plurals.bkx_picker_plural_add_sources, 2))
        val path = "/storage/emulated/0/Internal storage"
        assertEquals("Internal storage", copy.crumbLabel(StorageBreadcrumb("Internal storage", path)))
        assertEquals("Pasta: $path", copy.get(R.string.bkx_picker_fmt_entry_description, copy.fixed("Folder"), path))
        assertEquals("opaque transport diagnostic: $path", copy.error("opaque transport diagnostic: $path"))
    }

    @Test fun largeTextRtlFolderToggleDoesNotNavigate() {
        val root = "/storage/emulated/0"
        val folder = FilesystemBrowserEntry("$root/Long folder name", "Long folder name", FilesystemEntryKind.Directory)
        val state = FilesystemBrowserUiState(open = true, currentPath = root, listedPath = root,
            target = FilesystemSelectionTarget.BackupSource, requestId = "localization-fixture", entries = listOf(folder))
        val opened = mutableListOf<String>()
        val checked = mutableStateOf(false)
        composeRule.setContent { MaterialTheme {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f), LocalLayoutDirection provides LayoutDirection.Rtl) {
                Column(Modifier.width(280.dp)) {
                    StorageDirectoryEntryRow(folder, state, { opened.add(it) }, { error("Unexpected file selection") },
                        batchMode = true, batchEligible = true, checked = checked.value,
                        onToggle = { checked.value = !checked.value }, layout = StorageLayout.Grid)
                }
            }
        } }
        val toggle = composeRule.onNodeWithTag("storage-folder-check:${folder.path}", useUnmergedTree = true)
        toggle.assertIsDisplayed().assertIsEnabled().performClick().assertIsOn()
        composeRule.runOnIdle { check(opened.isEmpty()) }
        composeRule.onNodeWithTag("storage-entry:${folder.path}").performClick()
        composeRule.runOnIdle { assertEquals(listOf(folder.path), opened) }
    }
}
