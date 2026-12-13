package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class StorageEndpointBehaviorTest {
    @Test fun typedIdentities() = StorageEndpointBehaviorCases.identities()
    @Test fun localObservations() = StorageEndpointBehaviorCases.localEvidence()
    @Test fun providerAndRemoteObservations() = StorageEndpointBehaviorCases.providerEvidence()
}
