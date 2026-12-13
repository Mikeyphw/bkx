package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class RemovableVolumeBehaviorTest {
    @Test fun publicMountsAndLegacyPaths() = RemovableVolumeBehaviorCases.publicMountsAndLegacyPaths()
    @Test fun identitiesAndOrdering() = RemovableVolumeBehaviorCases.identitiesAndOrdering()
    @Test fun mountedStatePrecedence() = RemovableVolumeBehaviorCases.mountedStatePrecedence()
    @Test fun disconnectAndReplacement() = RemovableVolumeBehaviorCases.disconnectAndReplacement()
    @Test fun pickerAccessAndStaleListing() = RemovableVolumeBehaviorCases.pickerAccessAndStaleListing()
}
