package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StoragePickerViewportTest {
    @Test fun compactAndExpandedBoundaries() = StoragePickerViewportBehaviorCases.compactAndExpandedBoundaries()
    @Test fun confirmationPathRespectsMeasuredHeightAndSelectionMode() = StoragePickerViewportBehaviorCases.confirmationPathRespectsMeasuredHeightAndSelectionMode()
    @Test fun largeTextAndNarrowWindowBoundaries() = StoragePickerViewportBehaviorCases.largeTextAndNarrowWindowBoundaries()
    @Test fun compactNeverConfirmsHiddenFolder() = StoragePickerViewportBehaviorCases.compactNeverConfirmsHiddenFolder()
}
