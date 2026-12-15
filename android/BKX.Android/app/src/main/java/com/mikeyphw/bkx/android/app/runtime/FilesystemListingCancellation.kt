package com.mikeyphw.bkx.android.app.runtime

/** Per-request arbitration between queued dispatch, supersession and completion. */
internal class FilesystemListingCancellation {
    private enum class State { Queued, Dispatched, Superseded, Finished }
    private var state = State.Queued

    @Synchronized fun beginDispatch(): Boolean {
        if (state != State.Queued) return false
        state = State.Dispatched
        return true
    }

    /** True exactly once if the request may have reached the backend. */
    @Synchronized fun supersede(): Boolean = when (state) {
        State.Queued -> { state = State.Superseded; false }
        State.Dispatched -> { state = State.Superseded; true }
        State.Superseded, State.Finished -> false
    }

    @Synchronized fun isSuperseded(): Boolean = state == State.Superseded

    @Synchronized fun finish() { state = State.Finished }
}
