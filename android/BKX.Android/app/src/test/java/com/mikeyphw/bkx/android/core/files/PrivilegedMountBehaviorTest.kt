package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class PrivilegedMountBehaviorTest {
    @Test fun discoveryScopeAndRootGate() = PrivilegedMountBehaviorCases.discoveryScopeAndRootGate()
    @Test fun mountIdentityAndStaleSelection() = PrivilegedMountBehaviorCases.mountIdentityAndStaleSelection()
    @Test fun readOnlyDestinationGate() = PrivilegedMountBehaviorCases.readOnlyDestinationGate()
}
