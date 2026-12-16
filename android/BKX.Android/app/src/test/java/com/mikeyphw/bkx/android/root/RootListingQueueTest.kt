package com.mikeyphw.bkx.android.root

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RootListingQueueTest {
    @Test fun obsoleteListingLeavesQueueWithoutUnlockingBackup() = runBlocking {
        val lock=Mutex(locked=true); val superseded=AtomicBoolean(false); val called=AtomicBoolean(false)
        val queued=async { withSupersedableRootQueue(lock,superseded::get,{"cancelled"}) { called.set(true); "executed" } }
        yield(); superseded.set(true)
        check(withTimeout(1000) { queued.await() }=="cancelled" && lock.isLocked && !called.get())
        lock.unlock()
        check(withSupersedableRootQueue(lock,{false},{"cancelled"}) {"executed"}=="executed" && !lock.isLocked)
    }

    @Test fun supersededListingCannotDispatchEvenIfBackupReleasedLock() = runBlocking {
        val lock = Mutex()
        val called = AtomicBoolean(false)
        val result = withSupersedableRootQueue(lock, { true }, { "cancelled" }) {
            called.set(true)
            "executed"
        }
        check(result == "cancelled" && !called.get() && !lock.isLocked)
    }
}
