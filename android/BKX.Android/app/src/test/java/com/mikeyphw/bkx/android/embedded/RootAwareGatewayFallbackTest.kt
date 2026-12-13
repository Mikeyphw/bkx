package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.core.bridge.BridgeArtifact
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class RootAwareGatewayFallbackTest {
    private class Lane(var decision: String = "local", var binding: String = "a".repeat(64)) : EmbeddedRuntimeGateway {
        val actual = mutableListOf<BridgeRequestEnvelope>()
        val probes = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        var failActual = false
        var pauseProbe: CompletableDeferred<Unit>? = null
        val probeStarted = CompletableDeferred<Unit>()
        override suspend fun readinessJson() = "{}"
        override suspend fun progressJson(requestId: String) = "null"
        override suspend fun cancelJson(requestId: String): String {
            cancelled.add(requestId)
            pauseProbe?.complete(Unit)
            return result(requestId, BridgeResultStatus.Success)
        }
        override suspend fun executeJson(requestJson: String): String {
            val request = BridgeJson.json.decodeFromString<BridgeRequestEnvelope>(requestJson)
            if (request.operation == "storage.route_preflight") {
                probes.add(request.requestId)
                probeStarted.complete(Unit)
                pauseProbe?.await()
                val op = (request.payload.getValue("operation") as JsonPrimitive).content
                return BridgeJson.json.encodeToString(BridgeResultEnvelope(1, request.requestId, BridgeResultStatus.Success, artifacts = listOf(
                    BridgeArtifact("storage_route_preflight", "embedded://storage/route", metadata = mapOf("decision" to decision, "operation" to op, "binding" to binding)),
                )))
            }
            actual.add(request)
            if (failActual) error("uncertain transport failure after dispatch")
            return result(request.requestId, BridgeResultStatus.Success)
        }
        private fun result(id: String, status: BridgeResultStatus) = BridgeJson.json.encodeToString(BridgeResultEnvelope(1, id, status, "test"))
    }
    private fun request(id: String = "operation", saf: Boolean = false): String = BridgeJson.encodeRequest(BridgeRequestEnvelope(
        requestId = id, operation = "backup.create", payload = JsonObject(mapOf("saf_stage_only" to JsonPrimitive(saf))),
    ))
    @Test fun onlyPermissionPreflightChoosesRootAndBindingIsRequired() = runBlocking {
        val local = Lane("root"); val root = Lane()
        val gateway = RootAwareGateway(local, root, { true }, { RootAccessMode.Preferred })
        check(BridgeJson.parseFinalResult(gateway.executeJson(request()), "operation").status == BridgeResultStatus.Success)
        check(local.actual.isEmpty() && local.probes.size == 1 && root.probes.size == 1 && root.actual.size == 1)
        check((root.actual.single().payload["_bkx_route_binding"] as JsonPrimitive).content == "a".repeat(64))
        check(local.probes.single() != root.probes.single() && root.probes.single() != "operation")
    }
    @Test fun providerDisabledAndChangedBindingFailBeforeActualExecution() = runBlocking {
        val local = Lane("root"); val root = Lane(binding = "b".repeat(64)); var prompts = 0
        var mode = RootAccessMode.Disabled
        val gateway = RootAwareGateway(local, root, { prompts++; true }, { mode })
        check(BridgeJson.parseFinalResult(gateway.executeJson(request("disabled"))).status == BridgeResultStatus.Failure)
        mode = RootAccessMode.Preferred
        check(BridgeJson.parseFinalResult(gateway.executeJson(request("provider", true))).status == BridgeResultStatus.Failure)
        check(prompts == 0 && root.probes.isEmpty())
        check(BridgeJson.parseFinalResult(gateway.executeJson(request("changed"))).status == BridgeResultStatus.Failure)
        check(local.actual.isEmpty() && root.actual.isEmpty())
    }
    @Test fun executionFailureIsNotReplayedAndPreflightCancellationDoesNotDispatch() = runBlocking {
        val local = Lane(); val root = Lane(); local.failActual = true
        val gateway = RootAwareGateway(local, root, { true }, { RootAccessMode.Preferred })
        check(runCatching { gateway.executeJson(request("uncertain")) }.isFailure)
        check(local.actual.size == 1 && root.actual.isEmpty() && root.probes.isEmpty())
        val delayed = Lane("root"); delayed.pauseProbe = CompletableDeferred()
        val cancellable = RootAwareGateway(delayed, root, { true }, { RootAccessMode.Preferred })
        val execution = async { cancellable.executeJson(request("cancel")) }
        delayed.probeStarted.await()
        check(BridgeJson.parseFinalResult(cancellable.cancelJson("cancel"), "cancel").status == BridgeResultStatus.Success)
        check(BridgeJson.parseFinalResult(execution.await(), "cancel").status == BridgeResultStatus.Cancelled)
        check(delayed.actual.isEmpty() && delayed.cancelled.single() == delayed.probes.single() && root.probes.isEmpty())
    }
}
