package com.mikeyphw.bkx.android.root

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

/** A superseded read-only request can leave a serialized root queue without
 * touching the lock held by an unrelated operation. The owner always releases it. */
internal suspend fun <T> withSupersedableRootQueue(lock: Mutex, superseded: () -> Boolean,
    cancelled: () -> T, execute: suspend () -> T): T {
    while (!lock.tryLock()) {
        if (superseded()) return cancelled()
        delay(25)
    }
    try { return if (superseded()) cancelled() else execute() }
    finally { lock.unlock() }
}
