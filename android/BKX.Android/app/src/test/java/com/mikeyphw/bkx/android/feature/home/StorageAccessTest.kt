package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StorageAccessTest {
    @Test fun advertisedVersusActualGrants() = StorageAccessBehaviorCases.advertisedVersusActualGrants()
    @Test fun routeTruth() = StorageAccessBehaviorCases.routeTruth()
    @Test fun savedGrantAndAccessBoundaries() = StorageAccessBehaviorCases.savedGrantAndAccessBoundaries()
}
