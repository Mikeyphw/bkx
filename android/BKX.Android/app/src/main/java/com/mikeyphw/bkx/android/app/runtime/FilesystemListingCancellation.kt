package com.mikeyphw.bkx.android.app.runtime

/** Per-request arbitration between queued dispatch, supersession and completion. */
internal class FilesystemListingCancellation(private val externallySuperseded: () -> Boolean = { false }) {
    private enum class State { Queued, Dispatched, Superseded, Finished, SupersededFinished }
    private var state = State.Queued

    @Synchronized fun beginDispatch(): Boolean {
        if (state != State.Queued) return false
        if (externallySuperseded()) { state = State.Superseded; return false }
        state = State.Dispatched
        return true
    }

    /** True exactly once if the request may have reached the backend. */
    @Synchronized fun supersede(): Boolean = when (state) {
        State.Queued -> { state = State.Superseded; false }
        State.Dispatched -> { state = State.Superseded; true }
        State.Superseded, State.Finished, State.SupersededFinished -> false
    }

    @Synchronized fun isSuperseded(): Boolean = state == State.Superseded || state == State.SupersededFinished || (state != State.Finished && externallySuperseded())

    @Synchronized fun finish() { state = if (isSuperseded()) State.SupersededFinished else State.Finished }
}
