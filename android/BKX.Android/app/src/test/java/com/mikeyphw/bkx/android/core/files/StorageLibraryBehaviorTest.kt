package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class StorageLibraryBehaviorTest {
    @Test fun boundsAndReplacement() = StorageLibraryBehaviorCases.boundsAndReplacement()
    @Test fun durableVolumeRelocation() = StorageLibraryBehaviorCases.durableVolumeRelocation()
    @Test fun providerPermissionAndTarget() = StorageLibraryBehaviorCases.providerPermissionAndTarget()
    @Test fun routesAndStaging() = StorageLibraryBehaviorCases.routesAndStaging()
    @Test fun uncertainPersistenceFence() = StorageLibraryBehaviorCases.uncertainPersistenceFence()
    @Test fun redactedExport() = StorageLibraryBehaviorCases.redactedExport()
}
