package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StorageSavedUiTest {
    @Test fun favoriteUsesDurableCurrentIdentity() = StorageSavedUiBehaviorCases.favoriteUsesDurableCurrentIdentity()
    @Test fun requestLocalBoundedScrollMemory() = StorageSavedUiBehaviorCases.requestLocalBoundedScrollMemory()
    @Test fun favoritesAndRecentRemainIndependent() = StorageSavedUiBehaviorCases.favoritesAndRecentRemainIndependent()
}
