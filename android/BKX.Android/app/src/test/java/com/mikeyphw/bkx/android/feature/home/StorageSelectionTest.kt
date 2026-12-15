package com.mikeyphw.bkx.android.feature.home
import org.junit.Test
class StorageSelectionTest {
    @Test fun atomicAdditionAndLimits() = StorageSelectionBehaviorCases.atomicAdditionAndLimits()
    @Test fun staleAndUnsupportedSelections() = StorageSelectionBehaviorCases.staleAndUnsupportedSelections()
    @Test fun sharedPickerEntryPoints() = StorageSelectionBehaviorCases.sharedPickerEntryPoints()
    @Test fun labelsAndSingleSelection() = StorageSelectionBehaviorCases.labelsAndSingleSelection()
}
