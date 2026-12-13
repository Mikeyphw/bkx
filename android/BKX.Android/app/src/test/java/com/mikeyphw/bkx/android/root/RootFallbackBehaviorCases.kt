package com.mikeyphw.bkx.android.root

import com.mikeyphw.bkx.android.core.files.CapabilityState
import com.mikeyphw.bkx.android.core.files.ExternalPickerBehaviorCases
import com.mikeyphw.bkx.android.core.files.LocalStorageObservation
import com.mikeyphw.bkx.android.core.files.StorageCapability
import com.mikeyphw.bkx.android.core.files.StorageCapabilityDiscovery
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.settings.RootAccessMode

object RootFallbackBehaviorCases {
    fun policyMatrix() {
        for (mode in RootAccessMode.entries) for (needed in listOf(false, true)) for (granted in listOf(false, true)) for (provider in listOf(false, true)) {
            val expected = when {
                mode != RootAccessMode.Required && !needed -> RootExecutionRoute.Local
                mode == RootAccessMode.Disabled || !granted || provider -> RootExecutionRoute.Blocked
                else -> RootExecutionRoute.Root
            }
            check(RootFallbackPolicy.select(mode, needed, granted, provider) == expected)
        }
    }

    fun probeThenExecuteOnce() {
        val session = RootRouteSession()
        check(session.beginProbe(RootExecutionRoute.Local, "p-local"))
        check(session.progressTarget() == null)
        check(session.beginProbe(RootExecutionRoute.Root, "p-root"))
        check(session.beginExecution(RootExecutionRoute.Root, "operation"))
        check(session.progressTarget() == RouteTarget(RootExecutionRoute.Root, "operation", true))
        check(runCatching { session.beginExecution(RootExecutionRoute.Local, "operation") }.isFailure)
        check(runCatching { session.beginProbe(RootExecutionRoute.Local, "another") }.isFailure)
        check(session.cancel() == RouteTarget(RootExecutionRoute.Root, "operation", true))
    }

    fun cancellationBeforeDispatch() {
        val pending = RootRouteSession()
        check(pending.cancel() == null)
        check(!pending.beginProbe(RootExecutionRoute.Local, "p"))
        check(!pending.beginExecution(RootExecutionRoute.Local, "operation"))
        val session = RootRouteSession()
        check(session.beginProbe(RootExecutionRoute.Local, "p"))
        check(session.cancel() == RouteTarget(RootExecutionRoute.Local, "p", false))
        check(session.isCancelled())
        check(!session.beginProbe(RootExecutionRoute.Root, "root-probe"))
        check(!session.beginExecution(RootExecutionRoute.Root, "operation"))
    }

    fun conservativeCatalog() {
        val endpoint = StorageEndpoint.NativePath("/storage/emulated/0/BKX")
        val denied = LocalStorageObservation(exists = true, directory = true, readable = false, writable = false)
        val fallback = StorageCapabilityDiscovery.local(endpoint, false, null, denied, rootFallbackAvailable = true)
        check(fallback[StorageCapability.List].state == CapabilityState.Unknown)
        check(fallback[StorageCapability.Write].state == CapabilityState.Unknown)
        check(StorageCapabilityDiscovery.local(endpoint, false, null, denied)[StorageCapability.Read].state == CapabilityState.Unavailable)
        for (observation in listOf(denied.copy(mounted = false), denied.copy(readOnlyMount = true))) {
            check(StorageCapabilityDiscovery.local(endpoint, false, null, observation, true)[StorageCapability.Write].state == CapabilityState.Unavailable)
        }
        check(StorageCapabilityDiscovery.local(endpoint, true, "Protected destination", denied, true)[StorageCapability.Write].state == CapabilityState.Unavailable)
    }

    @JvmStatic fun main(args: Array<String>) {
        ExternalPickerBehaviorCases.main(args)
        policyMatrix(); probeThenExecuteOnce(); cancellationBeforeDispatch(); conservativeCatalog()
        println("STG06 root fallback behavior: 4 groups PASS")
    }
}
