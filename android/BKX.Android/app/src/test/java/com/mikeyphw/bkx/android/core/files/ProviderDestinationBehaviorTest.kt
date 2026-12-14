package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class ProviderDestinationBehaviorTest {
    @Test fun verifiedPublication() = ProviderDestinationBehaviorCases.verifiedPublication()
    @Test fun splitPublication() = ProviderDestinationBehaviorCases.splitPublication()
    @Test fun localPreflight() = ProviderDestinationBehaviorCases.localPreflight()
    @Test fun noOverwrite() = ProviderDestinationBehaviorCases.noOverwrite()
    @Test fun verificationAndRollback() = ProviderDestinationBehaviorCases.verificationAndRollback()
    @Test fun cancellation() = ProviderDestinationBehaviorCases.cancellation()
    @Test fun refuseUnsyncedIntent() = ProviderDestinationBehaviorCases.refuseUnsyncedIntent()
    @Test fun grantAndPicker() = ProviderDestinationBehaviorCases.grantAndPicker()
}
