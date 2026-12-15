package com.mikeyphw.bkx.android.embedded

/** A cancellation targets a request's actual runtime generation, never whichever
 * process happens to be current. Unknown early cancellations are bounded and
 * explicitly refused at capacity rather than evicting a pending cancellation. */
internal class RuntimeRequestBindings(private val earlyLimit: Int = 512) {
    internal class Entry(val id: String) {
        @Volatile var cancelled: Boolean = false
            internal set
        internal var session: Long? = null
    }
    sealed interface Cancellation {
        data class Bound(val session: Long) : Cancellation
        data object Recorded : Cancellation
        data object Finished : Cancellation
        data object Capacity : Cancellation
    }
    private val active = mutableMapOf<String, Entry>()
    private val early = LinkedHashSet<String>()
    private val finished = LinkedHashSet<String>()

    @Synchronized fun register(id: String): Entry {
        check(id !in active && id !in finished) { "Runtime request identity has already been used." }
        return Entry(id).also { entry ->
            entry.cancelled = early.remove(id)
            active[id] = entry
        }
    }
    @Synchronized fun bind(entry: Entry, session: Long, superseded: () -> Boolean = { false }): Boolean {
        check(active[entry.id] === entry && entry.session == null)
        if (entry.cancelled || superseded()) return false
        entry.session = session
        return true
    }
    @Synchronized fun cancel(id: String): Cancellation {
        val entry = active[id]
        if (entry != null) {
            entry.cancelled = true
            return entry.session?.let(Cancellation::Bound) ?: Cancellation.Recorded
        }
        if (id in finished) return Cancellation.Finished
        if (id in early) return Cancellation.Recorded
        if (early.size >= earlyLimit) return Cancellation.Capacity
        early.add(id)
        return Cancellation.Recorded
    }
    @Synchronized fun finish(entry: Entry) {
        if (active[entry.id] !== entry) return
        active.remove(entry.id)
        finished.add(entry.id)
        while (finished.size > 512) finished.remove(finished.first())
    }
    @Synchronized fun activeSession(id: String): Long? = active[id]?.session
}

/** Listing/probe failures are request-local, not authority to terminate a shared engine. */
internal object RuntimeRequestFailurePolicy {
    fun preserveSharedRuntime(operation: String, probedOperation: String? = null): Boolean =
        operation == "filesystem.list" || (operation == "storage.route_preflight" && probedOperation == "filesystem.list")
}
