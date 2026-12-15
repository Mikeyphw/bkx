package com.mikeyphw.bkx.android.feature.home
import org.junit.Test
class StorageListingStatusTest {
    @Test fun loadingAndFailureNeverExposeStaleRows() = StorageListingStatusBehaviorCases.loadingAndFailureNeverExposeStaleRows()
    @Test fun emptyFilteredAndIncompleteAreDistinct() = StorageListingStatusBehaviorCases.emptyFilteredAndIncompleteAreDistinct()
    @Test fun volumeObservationsAndSafeRecovery() = StorageListingStatusBehaviorCases.volumeObservationsAndSafeRecovery()
}
