package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class StorageQualificationBehaviorTest {
    @Test fun relocationAndReplacement() = StorageQualificationBehaviorCases.relocationAndReplacement()
    @Test fun claimSurvivesNeitherGenerationChangeNorReplay() = StorageQualificationBehaviorCases.claimSurvivesNeitherGenerationChangeNorReplay()
}
