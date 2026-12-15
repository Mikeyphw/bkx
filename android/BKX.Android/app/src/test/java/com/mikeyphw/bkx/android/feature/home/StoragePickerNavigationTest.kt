package com.mikeyphw.bkx.android.feature.home

import org.junit.Test

class StoragePickerNavigationTest {
    @Test fun internalAndExactPaths() = StoragePickerNavigationBehaviorCases.internalAndExactPaths()
    @Test fun remoteScopeAndRawIdentity() = StoragePickerNavigationBehaviorCases.remoteScopeAndRawIdentity()
    @Test fun removableRoutesDoNotEscapeOrGuess() = StoragePickerNavigationBehaviorCases.removableRoutesDoNotEscapeOrGuess()
}
