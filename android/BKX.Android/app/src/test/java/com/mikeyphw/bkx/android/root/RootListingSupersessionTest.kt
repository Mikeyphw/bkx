package com.mikeyphw.bkx.android.root

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class RootListingSupersessionTest {
    @Test fun supersededBeforeRegistrationNeverProbesOrExecutes() {
        val session = RootRouteSession { true }
        assertFalse(session.beginProbe(RootExecutionRoute.Local, "probe"))
        assertFalse(session.beginExecution(RootExecutionRoute.Root, "listing"))
        assertEquals(null, session.cancel())
    }
    @Test fun completedProbeCannotReceiveCancellationIntendedForNextStage() {
        val session = RootRouteSession()
        assertTrue(session.beginProbe(RootExecutionRoute.Local, "probe"))
        session.finishProbe("probe")
        assertEquals(null, session.cancel())
        assertFalse(session.beginExecution(RootExecutionRoute.Root, "listing"))
    }
    @Test fun supersessionDuringProbePreventsFallbackDispatch() {
        var superseded = false
        val session = RootRouteSession { superseded }
        assertTrue(session.beginProbe(RootExecutionRoute.Local, "probe"))
        superseded = true
        assertTrue(session.isCancelled())
        assertEquals(RouteTarget(RootExecutionRoute.Local, "probe", false), session.cancel())
        assertFalse(session.beginProbe(RootExecutionRoute.Root, "root-probe"))
        assertFalse(session.beginExecution(RootExecutionRoute.Root, "listing"))
    }
}
