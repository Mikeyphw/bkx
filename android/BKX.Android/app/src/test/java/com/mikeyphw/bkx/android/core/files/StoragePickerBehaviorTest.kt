package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class StoragePickerBehaviorTest {
    @Test fun routesAndCatalog() = StoragePickerBehaviorCases.routesAndCatalog()
    @Test fun scopeAndProvider() = StoragePickerBehaviorCases.scopeAndProvider()
    @Test fun listingAndEditor() = StoragePickerBehaviorCases.listingAndEditor()
}
