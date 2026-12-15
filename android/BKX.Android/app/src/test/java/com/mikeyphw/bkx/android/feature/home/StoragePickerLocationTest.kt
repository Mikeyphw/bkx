package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StoragePickerLocationTest {
    @Test fun exactCatalogAndGroups() = StoragePickerLocationBehaviorCases.exactCatalogAndGroups()
    @Test fun currentIdentityAndFreshness() = StoragePickerLocationBehaviorCases.currentIdentityAndFreshness()
    @Test fun remoteAndDestinationLimits() = StoragePickerLocationBehaviorCases.remoteAndDestinationLimits()
}
