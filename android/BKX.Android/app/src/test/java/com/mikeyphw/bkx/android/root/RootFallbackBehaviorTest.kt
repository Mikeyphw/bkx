package com.mikeyphw.bkx.android.root

import org.junit.Test

class RootFallbackBehaviorTest {
    @Test fun policyMatrix() = RootFallbackBehaviorCases.policyMatrix()
    @Test fun probeThenExecuteOnce() = RootFallbackBehaviorCases.probeThenExecuteOnce()
    @Test fun cancellationBeforeDispatch() = RootFallbackBehaviorCases.cancellationBeforeDispatch()
    @Test fun conservativeCatalog() = RootFallbackBehaviorCases.conservativeCatalog()
}
