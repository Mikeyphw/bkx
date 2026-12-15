package com.mikeyphw.bkx.android.root

import com.mikeyphw.bkx.android.core.settings.RootAccessMode

/** A permission probe can authorize selection of a route, never a second execution. */
internal object RootFallbackPolicy {
    fun select(mode: RootAccessMode, requiresRoot: Boolean, rootAvailable: Boolean, safStageOnly: Boolean): RootExecutionRoute {
        val privileged = mode == RootAccessMode.Required || requiresRoot
        if (!privileged) return RootExecutionRoute.Local
        return if (mode == RootAccessMode.Disabled || safStageOnly || !rootAvailable) RootExecutionRoute.Blocked else RootExecutionRoute.Root
    }
}

internal data class RouteTarget(val route: RootExecutionRoute, val id: String, val executing: Boolean)

/** Progress/cancellation follow the active stage, even if settings change mid-request. */
internal class RootRouteSession(private val superseded: () -> Boolean = { false }) {
    private var cancelled = false
    private var target: RouteTarget? = null
    private var dispatched = false

    @Synchronized fun beginProbe(route: RootExecutionRoute, id: String): Boolean {
        check(!dispatched)
        if (isCancelled()) return false
        target = RouteTarget(route, id, false)
        return true
    }

    @Synchronized fun beginExecution(route: RootExecutionRoute, id: String): Boolean {
        check(!dispatched) { "A storage request must never be dispatched twice." }
        if (isCancelled()) return false
        dispatched = true
        target = RouteTarget(route, id, true)
        return true
    }

    @Synchronized fun progressTarget(): RouteTarget? = target?.takeIf { it.executing }
    @Synchronized fun cancel(): RouteTarget? {
        cancelled = true
        return target
    }
    @Synchronized fun finishProbe(id: String) {
        if (target?.id == id && target?.executing == false) target = null
    }
    @Synchronized fun isCancelled(): Boolean = cancelled || superseded()
}
