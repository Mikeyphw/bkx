package com.mikeyphw.bkx.android.feature.home
import org.junit.Test
class StorageExternalAppTest {
    @Test fun groupingAndExactRoutes() = StorageExternalAppBehaviorCases.groupingAndExactRoutes()
    @Test fun targetAndGrantBoundaries() = StorageExternalAppBehaviorCases.targetAndGrantBoundaries()
    @Test fun labelsAndMissingMetadata() = StorageExternalAppBehaviorCases.labelsAndMissingMetadata()
}
