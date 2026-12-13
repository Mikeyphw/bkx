package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class ExternalPickerBehaviorTest {
    @Test fun operationBoundaries() = ExternalPickerBehaviorCases.operationBoundaries()
    @Test fun advertisedChoices() = ExternalPickerBehaviorCases.advertisedChoices()
    @Test fun grantAndResultBoundaries() = ExternalPickerBehaviorCases.grantAndResultBoundaries()
}
