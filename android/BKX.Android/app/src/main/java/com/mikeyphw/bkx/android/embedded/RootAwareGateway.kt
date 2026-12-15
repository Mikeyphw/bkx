package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.core.bridge.BridgeError
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestIdPolicy
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import com.mikeyphw.bkx.android.root.RootBkxServiceClient
import com.mikeyphw.bkx.android.root.RootExecutionRoute
import com.mikeyphw.bkx.android.root.RootFallbackPolicy
import com.mikeyphw.bkx.android.root.RootRouteSession
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

class RootAccessRequiredException : IllegalStateException(
    "BKX root access is required but was not granted by the device root manager.",
)

/** Read-only operation-specific preflight, followed by exactly one execution route. */
class RootAwareGateway internal constructor(
    private val localGateway: EmbeddedRuntimeGateway,
    private val rootGateway: EmbeddedRuntimeGateway,
    private val rootAvailable: suspend () -> Boolean,
    private val modeProvider: () -> RootAccessMode,
) : EmbeddedRuntimeGateway {
    constructor(localGateway: EmbeddedRuntimeGateway, rootClient: RootBkxServiceClient,
        modeProvider: () -> RootAccessMode = { RootAccessMode.Preferred }) : this(
        localGateway, object : EmbeddedRuntimeGateway {
            override suspend fun readinessJson() = rootClient.readinessJson()
            override suspend fun executeJson(requestJson: String) = rootClient.executeJson(requestJson)
            override suspend fun executeCancellableJson(requestJson: String, superseded: () -> Boolean) = rootClient.executeCancellableJson(requestJson, superseded)
            override suspend fun progressJson(requestId: String) = rootClient.progressCancellableJson(requestId)
            override suspend fun cancelJson(requestId: String) = rootClient.cancelCancellableJson(requestId)
        }, rootClient::rootAvailable, modeProvider,
    )

    private val lock = Any()
    private val sessions = mutableMapOf<String, RootRouteSession>()
    private val finished = LinkedHashSet<String>()
    private val pendingCancel = LinkedHashSet<String>()

    override suspend fun readinessJson(): String = when (modeProvider()) {
        RootAccessMode.Disabled -> localGateway.readinessJson()
        RootAccessMode.Required -> if (rootAvailable()) rootGateway.readinessJson() else throw RootAccessRequiredException()
        RootAccessMode.Preferred -> {
            try {
                if (rootAvailable()) rootGateway.readinessJson() else localGateway.readinessJson()
            } catch (exc: CancellationException) { throw exc }
            catch (_: Exception) { localGateway.readinessJson() }
        }
    }

    override suspend fun executeJson(requestJson: String): String = executeWithStorageReview(requestJson) { }

    override suspend fun executeCancellableJson(requestJson: String, superseded: () -> Boolean): String = executeWithStorageReview(requestJson, superseded) { }

    /** Revalidate app-owned grants and the UUID observation after the native mount probe. */
    internal suspend fun executeWithStorageReview(requestJson: String, superseded: () -> Boolean = { false }, review: suspend () -> Unit): String {
        val request = BridgeJson.json.decodeFromString<BridgeRequestEnvelope>(requestJson)
        val id = request.requestId
        require(BINDING !in request.payload && request.operation != PROBE) { "Route preflight fields are reserved for the gateway." }
        val session = synchronized(lock) {
            check(id !in sessions && id !in finished) { "Request identity has already been used." }
            RootRouteSession(superseded).also {
                if (pendingCancel.remove(id)) it.cancel()
                sessions[id] = it
            }
        }
        try {
            val mode = modeProvider()
            val providerStream = com.mikeyphw.bkx.android.core.files.providerDocumentRefs(request.operation, request.payload).isNotEmpty()
            val safOnly = com.mikeyphw.bkx.android.core.files.SavedStoragePolicy.RESOLUTIONS in request.payload || providerStream || (request.payload["saf_stage_only"] as? JsonPrimitive)?.booleanOrNull == true
            if (session.isCancelled()) return cancelled(id)
            var binding: String? = null
            var route = RootExecutionRoute.Local
            val privilegedPicker = request.operation == "storage.privileged_mounts" ||
                (request.operation in setOf("filesystem.list", "filesystem.stat") && "privileged_mount_identity" in request.payload)
            if (mode == RootAccessMode.Required || privilegedPicker) {
                if (mode == RootAccessMode.Disabled || safOnly) return denied(id, safOnly)
                val available = rootAvailable()
                if (session.isCancelled()) return cancelled(id)
                if (!available) return denied(id, safOnly)
                route = RootExecutionRoute.Root
            }
            if (request.operation in STORAGE_OPERATIONS) {
                val first = probe(request, session, route) ?: return cancelled(id)
                if (first.status != BridgeResultStatus.Success) return resultFor(first, id)
                val initial = assessment(first, request.operation)
                binding = initial.second
                if (initial.first) {
                    if (route == RootExecutionRoute.Root) return denied(id, safOnly)
                    val available = mode == RootAccessMode.Preferred && !safOnly && !session.isCancelled() && rootAvailable()
                    route = RootFallbackPolicy.select(mode, true, available, safOnly)
                    if (session.isCancelled()) return cancelled(id)
                    if (route == RootExecutionRoute.Blocked) return denied(id, safOnly)
                    val privileged = probe(request, session, route) ?: return cancelled(id)
                    if (privileged.status != BridgeResultStatus.Success) return resultFor(privileged, id)
                    val verified = assessment(privileged, request.operation)
                    if (verified.first || verified.second != binding) return failure(id, "validation", "Storage identity changed or root access could not be verified; preview again.")
                }
            }
            if (safOnly) {
                if (route != RootExecutionRoute.Local) return denied(id, true)
                review()
            }
            if (!session.beginExecution(route, id)) return cancelled(id)
            val bound = if (binding == null) request else request.copy(payload = JsonObject(request.payload + (BINDING to JsonPrimitive(binding))))
            // Once dispatched, return its result or propagate its failure; never retry as root.
            return gateway(route).executeCancellableJson(BridgeJson.encodeRequest(bound), session::isCancelled)
        } finally {
            synchronized(lock) {
                sessions.remove(id)
                remember(finished, id)
            }
        }
    }

    private suspend fun probe(request: BridgeRequestEnvelope, session: RootRouteSession, route: RootExecutionRoute): BridgeResultEnvelope? {
        val id = "route-${UUID.randomUUID()}"
        if (!session.beginProbe(route, id)) return null
        val probe = BridgeRequestEnvelope(requestId = id, operation = PROBE, payload = JsonObject(mapOf(
            "operation" to JsonPrimitive(request.operation), "payload" to request.payload,
        )))
        val raw = try { gateway(route).executeCancellableJson(BridgeJson.encodeRequest(probe), session::isCancelled) }
        finally { session.finishProbe(id) }
        if (session.isCancelled()) return null
        return BridgeJson.parseFinalResult(raw, id)
    }

    private fun assessment(result: BridgeResultEnvelope, operation: String): Pair<Boolean, String> {
        val a = result.artifacts.single()
        require(a.label == "storage_route_preflight" && a.path == "embedded://storage/route" && a.metadata["operation"] == operation)
        val decision = a.metadata["decision"]
        val binding = a.metadata["binding"].orEmpty()
        require(decision == "local" || decision == "root")
        require(binding.matches(Regex("[a-f0-9]{64}")))
        return (decision == "root") to binding
    }

    override suspend fun progressJson(requestId: String): String {
        BridgeRequestIdPolicy.requireValid(requestId)
        val target = synchronized(lock) { sessions[requestId]?.progressTarget() } ?: return "null"
        return gateway(target.route).progressJson(target.id)
    }

    override suspend fun cancelJson(requestId: String): String {
        BridgeRequestIdPolicy.requireValid(requestId)
        val target = synchronized(lock) {
            val session = sessions[requestId]
            if (session == null && requestId !in finished && requestId !in pendingCancel) {
                if (pendingCancel.size >= 128) return failure(requestId, "validation", "Early cancellation capacity exhausted; request not acknowledged.")
                pendingCancel.add(requestId)
            }
            session?.cancel()
        }
        if (target != null) {
            val result = BridgeJson.parseFinalResult(gateway(target.route).cancelJson(target.id), target.id)
            if (target.executing || result.status != BridgeResultStatus.Success) return resultFor(result, requestId)
        }
        return BridgeJson.json.encodeToString(BridgeResultEnvelope(1, requestId, BridgeResultStatus.Success, "Cancellation recorded before dispatch or request already finished."))
    }

    private fun remember(set: LinkedHashSet<String>, id: String) {
        set.add(id)
        while (set.size > 128) set.remove(set.first())
    }
    private fun gateway(route: RootExecutionRoute) = when (route) {
        RootExecutionRoute.Local -> localGateway
        RootExecutionRoute.Root -> rootGateway
        RootExecutionRoute.Blocked -> error("Blocked storage route")
    }
    private fun resultFor(result: BridgeResultEnvelope, id: String) = BridgeJson.json.encodeToString(result.copy(requestId = id))
    private fun cancelled(id: String) = BridgeJson.json.encodeToString(BridgeResultEnvelope(1, id, BridgeResultStatus.Cancelled, "Cancelled before storage execution."))
    private fun failure(id: String, code: String, text: String) = BridgeJson.json.encodeToString(BridgeResultEnvelope(1, id, BridgeResultStatus.Failure, text, listOf(BridgeError(code, text))))
    private fun denied(id: String, safOnly: Boolean) = failure(id, "permission_denied", if (safOnly)
        "Provider access requires the app-owned engine. Stage provider documents or choose locally accessible paths; privileged provider access is not supported."
    else "Selected paths require root access. Enable the preferred or required root route and grant BKX access, or choose an accessible location.")

    private companion object {
        const val PROBE = "storage.route_preflight"
        const val BINDING = "_bkx_route_binding"
        val STORAGE_OPERATIONS = setOf("filesystem.list", "filesystem.stat", "archive.info", "archive.browse", "archive.verify", "archive.list", "backup.plan", "backup.create", "restore.preview", "restore.extract", "transfer.plan", "transfer.run", "backup.snapshot", "repository.init", "repository.check", "repository.prune", "snapshots.list", "snapshots.browse", "snapshots.show", "snapshots.diff", "snapshots.forget", "snapshots.restore", "retention.apply", "jobs.plan", "jobs.run", "runs.replay")
    }
}
