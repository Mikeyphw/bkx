package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class ProviderDescriptorBehaviorTest {
    @Test fun offerValidationAndRedaction() = ProviderDescriptorBehaviorCases.offerValidationAndRedaction()
    @Test fun directSelectionAndDraftBinding() = ProviderDescriptorBehaviorCases.directSelectionAndDraftBinding()
    @Test fun exactHandshakeAndRefusal() = ProviderDescriptorBehaviorCases.exactHandshakeAndRefusal()
}
