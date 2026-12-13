package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class ProviderSourceBehaviorTest {
    @Test fun providerIdentity() = ProviderSourceBehaviorCases.uriIdentity()
    @Test fun mixedBackupDraft() = ProviderSourceBehaviorCases.mixedDraft()
    @Test fun boundedStagingAndLeaseValidation() = ProviderSourceBehaviorCases.boundedStaging()
    @Test fun appOwnedStagingBoundary() = ProviderSourceBehaviorCases.rootBoundary()
}
