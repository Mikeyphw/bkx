package com.mikeyphw.bkx.android.embedded

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class RuntimeRequestBindingsTest {
    @Test fun earlyCancellationCannotBeEvictedByUnrelatedFlood() {
        val bindings = RuntimeRequestBindings(2)
        assertEquals(RuntimeRequestBindings.Cancellation.Recorded, bindings.cancel("target"))
        assertEquals(RuntimeRequestBindings.Cancellation.Recorded, bindings.cancel("other"))
        assertEquals(RuntimeRequestBindings.Cancellation.Capacity, bindings.cancel("overflow"))
        val target = bindings.register("target")
        assertTrue(target.cancelled)
        assertFalse(bindings.bind(target, 1))
        bindings.finish(target)
        assertEquals(RuntimeRequestBindings.Cancellation.Finished, bindings.cancel("target"))
    }
    @Test fun cancellationRemainsBoundToOldRuntimeNotReplacementOrBackup() {
        val bindings = RuntimeRequestBindings()
        val listing = bindings.register("listing")
        val backup = bindings.register("backup")
        assertTrue(bindings.bind(listing, 41))
        assertTrue(bindings.bind(backup, 42))
        assertEquals(RuntimeRequestBindings.Cancellation.Bound(41), bindings.cancel("listing"))
        assertTrue(listing.cancelled)
        assertFalse(backup.cancelled)
        assertEquals(42L, bindings.activeSession("backup"))
        bindings.finish(listing)
        assertEquals(RuntimeRequestBindings.Cancellation.Finished, bindings.cancel("listing"))
        assertFalse(backup.cancelled)
    }
    @Test fun supersessionBeforeBindingNeverTargetsAProcess() {
        val bindings = RuntimeRequestBindings()
        val entry = bindings.register("request")
        assertFalse(bindings.bind(entry, 17) { true })
        assertEquals(null, bindings.activeSession("request"))
        assertEquals(RuntimeRequestBindings.Cancellation.Recorded, bindings.cancel("request"))
    }
    @Test fun onlyListingAndItsProbeHaveRequestLocalFailurePolicy() {
        assertTrue(RuntimeRequestFailurePolicy.preserveSharedRuntime("filesystem.list"))
        assertTrue(RuntimeRequestFailurePolicy.preserveSharedRuntime("storage.route_preflight", "filesystem.list"))
        assertFalse(RuntimeRequestFailurePolicy.preserveSharedRuntime("storage.route_preflight", "backup.create"))
        assertFalse(RuntimeRequestFailurePolicy.preserveSharedRuntime("backup.create", "filesystem.list"))
        assertFalse(RuntimeRequestFailurePolicy.preserveSharedRuntime("storage.route_preflight"))
    }
}
