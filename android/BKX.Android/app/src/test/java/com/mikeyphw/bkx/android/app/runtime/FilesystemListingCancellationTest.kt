package com.mikeyphw.bkx.android.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class FilesystemListingCancellationTest {
    @Test fun queuedRequestIsSuppressedWithoutSendingBackendCancellation() {
        val request = FilesystemListingCancellation()
        assertFalse(request.supersede())
        assertFalse(request.beginDispatch())
        assertFalse(request.supersede())
    }
    @Test fun dispatchedRequestSendsCancellationOnlyOnce() {
        val request = FilesystemListingCancellation()
        val other = FilesystemListingCancellation()
        assertTrue(request.beginDispatch())
        assertTrue(request.supersede())
        assertFalse(request.supersede())
        assertTrue(other.beginDispatch())
        other.finish()
        assertFalse(other.supersede())
    }
    @Test fun completionPreventsLateCancellation() {
        val request = FilesystemListingCancellation()
        assertTrue(request.beginDispatch())
        request.finish()
        assertFalse(request.supersede())
    }
    @Test fun dispatchTokenRemainsSupersededDuringBackendReadiness() {
        val request = FilesystemListingCancellation()
        assertTrue(request.beginDispatch())
        assertFalse(request.isSuperseded())
        assertTrue(request.supersede())
        assertTrue(request.isSuperseded())
    }
    @Test fun dispatchAndSupersessionRaceHasExactlyOneSafeOutcome() {
        repeat(100) {
            val request = FilesystemListingCancellation()
            val gate = CountDownLatch(1)
            val dispatch = AtomicBoolean()
            val cancel = AtomicBoolean()
            val first = Thread { gate.await(); dispatch.set(request.beginDispatch()) }
            val second = Thread { gate.await(); cancel.set(request.supersede()) }
            first.start(); second.start(); gate.countDown(); first.join(); second.join()
            assertTrue(dispatch.get() == cancel.get())
            assertFalse(request.beginDispatch())
            assertFalse(request.supersede())
        }
    }
    @Test fun finishingDoesNotReviveSupersededDispatchClosure() {
        val request = FilesystemListingCancellation()
        check(request.beginDispatch())
        check(request.supersede())
        request.finish()
        check(request.isSuperseded())
        check(!request.beginDispatch() && !request.supersede())
        val queued = FilesystemListingCancellation()
        check(!queued.supersede())
        queued.finish()
        check(queued.isSuperseded())
    }
    @Test fun supersessionBeforeCoordinatorRegistrationSuppressesDispatch() {
        val cancelled=AtomicBoolean(true)
        val late=FilesystemListingCancellation(cancelled::get)
        assertFalse(late.beginDispatch()); assertTrue(late.isSuperseded())
        cancelled.set(false); assertTrue(late.isSuperseded())
        val during=FilesystemListingCancellation(cancelled::get)
        assertTrue(during.beginDispatch()); cancelled.set(true)
        assertTrue(during.isSuperseded()); assertTrue(during.supersede()); during.finish()
        assertTrue(during.isSuperseded()); assertFalse(during.supersede())
    }
}
