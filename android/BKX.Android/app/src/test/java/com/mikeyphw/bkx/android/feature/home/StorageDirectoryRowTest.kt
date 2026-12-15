package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StorageDirectoryRowTest {
    @Test fun largeListingIndexAndAmbiguousPaths() = StorageDirectoryRowBehaviorCases.largeListingIndexAndAmbiguousPaths()
    @Test fun kindsAndSingleAction() = StorageDirectoryRowBehaviorCases.kindsAndSingleAction()
    @Test fun metadataAndFreshness() = StorageDirectoryRowBehaviorCases.metadataAndFreshness()
    @Test fun scopedAndRemovableRoutes() = StorageDirectoryRowBehaviorCases.scopedAndRemovableRoutes()
}
