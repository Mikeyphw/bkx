package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class VolumeBackupTriggerBehaviorTest {
    @Test fun optInAndRemoval() = VolumeBackupTriggerBehaviorCases.optInAndRemoval()
    @Test fun matchingAndDuplicateEvents() = VolumeBackupTriggerBehaviorCases.matchingAndDuplicateEvents()
    @Test fun revisionGenerationAndTimeout() = VolumeBackupTriggerBehaviorCases.revisionGenerationAndTimeout()
    @Test fun removalAndInterruption() = VolumeBackupTriggerBehaviorCases.removalAndInterruption()
    @Test fun unavailableAndAmbiguousVolumes() = VolumeBackupTriggerBehaviorCases.unavailableAndAmbiguousVolumes()
    @Test fun productionDiscoveryIntegration() = VolumeBackupTriggerBehaviorCases.productionDiscoveryIntegration()
    @Test fun uncertainPersistenceFence() = VolumeBackupTriggerBehaviorCases.uncertainPersistenceFence()
    @Test fun mountIdentityParserAndInvalidState() = VolumeBackupTriggerBehaviorCases.mountIdentityParserAndInvalidState()
}
