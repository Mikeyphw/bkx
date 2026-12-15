package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoragePickerAccessibilityTest {
    @Test fun fontScaleWidensCellsAndPreservesPreference() {
        assertEquals(128f, StoragePickerAccessibilityPolicy.cellWidth(128f, 1f))
        assertEquals(256f, StoragePickerAccessibilityPolicy.cellWidth(128f, 2f))
        assertEquals(384f, StoragePickerAccessibilityPolicy.cellWidth(192f, 2f))
        assertTrue(StoragePickerAccessibilityPolicy.nameLines(2f) > StoragePickerAccessibilityPolicy.nameLines(1f))
        assertTrue(StoragePickerAccessibilityPolicy.detailLines(2f) > StoragePickerAccessibilityPolicy.detailLines(1f))
        assertEquals(128f, StoragePickerAccessibilityPolicy.cellWidth(128f, Float.NaN))
    }

    @Test fun localeFormattingDoesNotRoundExactFileSizeLimit() {
        val english = StorageLocalizedFormatting(Locale.US)
        val portuguese = StorageLocalizedFormatting(Locale("pt", "BR"))
        assertEquals("4,294,967,295", english.number(4294967295L))
        assertEquals("4.294.967.295", portuguese.number(4294967295L))
        assertEquals("1.5 KiB", english.bytes(1536))
        assertEquals("1,5 KiB", portuguese.bytes(1536))
        assertEquals("0 B", portuguese.bytes(0))
        assertTrue(english.time(0) != portuguese.time(0))
    }

    @Test fun translatedRootDoesNotTranslateAnIdenticallyNamedUserFolder() {
        val root = "/storage/emulated/0"
        val path = "$root/Internal storage"
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            requestId = "localization", currentPath = path, listedPath = path)
        val crumbs = StoragePickerNavigationPolicy.resolve(state).breadcrumbs
        assertEquals(listOf(root, path), crumbs.map { it.path })
        assertTrue(crumbs.first().internalRoot)
        assertTrue(!crumbs.last().internalRoot)
        assertEquals("Internal storage", crumbs.last().label)
    }

    @Test fun providerDetailFragmentsPreserveAccessTruth() {
        val access = StorageAccessPolicy.picker(FilesystemSelectionTarget.BackupArchiveDestination, ExternalPickerAction.OpenTree)
        assertEquals(StorageAccessStatus.RetentionRequired, access.status)
        assertEquals(access.detail, access.detailParts.joinToString(" "))
        assertEquals(2, access.detailParts.size)
        assertTrue(access.detailParts.first().contains("read/write"))
    }

    @Test fun structuredCatalogDetailsRetainExactLimitAndPath() {
        val path = "/storage/ABCD-1234"
        val endpoint = StorageEndpoint.RemovableVolume(path, "ABCD-1234")
        val capabilities = StorageCapabilityDiscovery.local(endpoint, true, null,
            LocalStorageObservation(exists = true, directory = true, readable = true, writable = true, mounted = true,
                freeBytes = 1536L, maxFileBytes = 4294967295L))
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupDestination,
            requestId = "localization", storageCatalog = listOf(StorageCatalogEntry("USB", capabilities)))
        val row = StoragePickerLocationPolicy.items(state, true).single()
        assertEquals(path, row.choice.path)
        assertTrue(row.fileLimitRelevant)
        assertEquals(4294967295L, row.maxFileBytes)
        assertEquals(1536L, row.freeBytes)
    }
    @Test fun catalogFallbackMarkerIsNotInferredFromOpaqueName() {
        val path = "/storage/ABCD-1234"
        val endpoint = StorageEndpoint.RemovableVolume(path, "ABCD-1234")
        val report = StorageCapabilityDiscovery.local(endpoint, true, null,
            LocalStorageObservation(exists = true, directory = true, readable = true, mounted = true))
        val opaque = StorageCatalogEntry("USB · root fallback if needed", report)
        val state = FilesystemBrowserUiState(open = true, target = FilesystemSelectionTarget.BackupSource,
            requestId = "localization", currentPath = path, listedPath = path, storageCatalog = listOf(opaque))
        val item = StoragePickerLocationPolicy.items(state, true).single()
        assertTrue(!item.rootFallbackLabel)
        val crumb = StoragePickerNavigationPolicy.resolve(state).breadcrumbs.single()
        assertEquals(opaque.label, crumb.label)
        assertTrue(!crumb.rootFallbackLabel)
        val updated = state.copy(storageCatalog = listOf(opaque.copy(rootFallbackLabel = true)))
        assertTrue(StoragePickerLocationPolicy.items(updated, true).single().rootFallbackLabel)
        assertTrue(StoragePickerNavigationPolicy.resolve(updated).breadcrumbs.single().rootFallbackLabel)
    }
}
