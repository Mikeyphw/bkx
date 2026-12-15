package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.automation.BkxVolumeBackupTrigger
import com.mikeyphw.bkx.android.core.bridge.BridgeArtifact
import com.mikeyphw.bkx.android.core.bridge.BridgeError
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.files.MAX_PROVIDER_STAGED_BYTES
import com.mikeyphw.bkx.android.core.files.ProviderDestinationPort
import com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection
import com.mikeyphw.bkx.android.core.files.ProviderPublicationCancelled
import com.mikeyphw.bkx.android.core.files.ProviderPublicationException
import com.mikeyphw.bkx.android.core.files.ProviderStagedItem
import com.mikeyphw.bkx.android.core.files.ProviderStagingPort
import com.mikeyphw.bkx.android.core.files.SavedStorageReference
import com.mikeyphw.bkx.android.core.files.SavedStoragePolicy
import com.mikeyphw.bkx.android.core.files.StorageCatalogEntry
import com.mikeyphw.bkx.android.core.files.isProviderTreeRoot
import com.mikeyphw.bkx.android.core.jobs.SavedJobBridgeCodec
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Runs on the app-owned side of the native boundary, for UI, schedules and
 * Tasker alike. Never takes a permission or retries a dispatched mutation.
 * Durable storage references stay in the job; the engine receives only a
 * revision-bound, per-execution resolution and verified route preflight.
 */
class SavedStorageGateway(
    private val delegate: RootAwareGateway,
    private val staging: ProviderStagingPort,
    private val destinationPort: ProviderDestinationPort,
    private val freshCatalog: suspend () -> List<StorageCatalogEntry>,
) : EmbeddedRuntimeGateway {
    private enum class Phase { Preparing, Executing, Publishing, Committed, Finished }
    private class Session {
        var phase = Phase.Preparing
        var cancelled = false
        var preparation: Deferred<*>? = null
        fun checkpoint() = synchronized(this) { if (cancelled) throw ProviderPublicationCancelled() }
    }
    private val sessions = ConcurrentHashMap<String, Session>()
    private val completed = LinkedHashSet<String>()
    private val completedLock = Any()
    private fun remember(id: String) = synchronized(completedLock) {
        completed += id
        while (completed.size > 512) completed.remove(completed.first())
    }
    private fun wasCompleted(id: String) = synchronized(completedLock) { id in completed }
    override suspend fun readinessJson() = delegate.readinessJson()
    override suspend fun progressJson(requestId: String): String = delegate.progressJson(requestId)

    override suspend fun executeCancellableJson(requestJson: String, superseded: () -> Boolean): String {
        val request = BridgeJson.json.decodeFromString(BridgeRequestEnvelope.serializer(), requestJson)
        // This entrypoint is used for read-only picker listings, never saved-job execution.
        require(request.operation == "filesystem.list")
        return delegate.executeCancellableJson(requestJson, superseded)
    }

    override suspend fun executeJson(requestJson: String): String {
        val request = BridgeJson.json.decodeFromString(BridgeRequestEnvelope.serializer(), requestJson)
        require(SavedStoragePolicy.RESOLUTIONS !in request.payload) { "Saved storage resolution is reserved for the app owner." }
        if (request.operation !in setOf("jobs.plan", "jobs.run")) return delegate.executeJson(requestJson)
        val session = Session()
        check(!wasCompleted(request.requestId) && sessions.putIfAbsent(request.requestId, session) == null) { "Saved job request has already been used." }
        val staged = mutableListOf<ProviderStagedItem>()
        var output: ProviderDestinationSelection? = null
        var claimed = false
        var reviewedRefs = emptyList<SavedStorageReference>()
        var reviewedJob: com.mikeyphw.bkx.android.core.jobs.SavedJob? = null
        var result: BridgeResultEnvelope? = null
        val cleanupErrors = mutableListOf<BridgeError>()
        try {
            val prepared = coroutineScope {
                val child = async(start = CoroutineStart.LAZY) {
                    session.checkpoint()
                    val jobId = (request.payload["job_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    require(jobId.isNotBlank()) { "Saved job ID is required." }
                    val lookup = BridgeRequestEnvelope(requestId = "saved-storage-${UUID.randomUUID()}", operation = "jobs.show", payload = buildJsonObject { put("job_id", jobId) })
                    val read = BridgeJson.parseFinalResult(delegate.executeJson(BridgeJson.encodeRequest(lookup)), lookup.requestId)
                    check(read.status == BridgeResultStatus.Success) { "Could not resolve the saved job." }
                    val job = SavedJobBridgeCodec.decodeArtifacts(read.artifacts).single()
                    check(job.jobId == jobId) { "Saved job lookup returned a different identity." }
                    BkxVolumeBackupTrigger.requireAuthorized(request.requestId, job)
                    reviewedJob = job
                    val params = job.operation.parameters
                    val sources = (params["sources"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.contentOrNull ?: error("Saved source must be a path or persistent identity.") }.orEmpty()
                    val dest = (params["destination"] as? JsonPrimitive)?.contentOrNull
                    val refs = SavedStoragePolicy.references(job.operation.operation, sources, dest, (params["direction"] as? JsonPrimitive)?.contentOrNull)
                    (sources + listOfNotNull(dest)).forEach(SavedStoragePolicy::requirePersistablePath)
                    if (refs.isEmpty()) return@async request
                    reviewedRefs = refs
                    val expected = request.payload["expected_revision"]?.let { (it as? JsonPrimitive)?.longOrNull ?: error("Invalid expected saved-job revision.") }
                    check(expected == null || expected == job.revision) { "The saved job changed. Reopen it before running." }
                    check(request.operation == "jobs.plan" || job.enabled) { "The saved job is disabled." }
                    val repoOverride = (request.payload["repository_ref"] as? JsonPrimitive)?.contentOrNull
                    check(permitsSavedStorageOverrides(request.payload) && (repoOverride.isNullOrBlank() || repoOverride == job.operation.repositoryRef)) { "Saved storage jobs do not support execution overrides." }
                    val catalog = if (refs.any { !it.provider }) freshCatalog() else emptyList()
                    val resolved = linkedMapOf<String, JsonObject>()
                    var remaining = MAX_PROVIDER_STAGED_BYTES
                    for (ref in refs) {
                        session.checkpoint()
                        if (!ref.provider) {
                            val volume = SavedStoragePolicy.resolveVolume(ref, catalog)
                            check(File(volume.path).exists() && File(volume.path).canonicalPath == volume.path) { "Saved volume location no longer exists or has changed." }
                            resolved[ref.value] = buildJsonObject { put("path", volume.path); put("root", volume.root) }
                        } else if (ref.destination) {
                            val selection = destinationPort.select(ref.value, persistable = false)
                            output = selection
                            check(destinationPort.ready(selection)) { "Saved provider destination is unavailable." }
                            resolved[ref.value] = buildJsonObject { put("path", File(selection.stagingDirectory).canonicalPath) }
                        } else {
                            check(staging.hasPersistedReadGrant(ref.value)) { "Saved provider read grant was revoked. Edit the job and select the content again." }
                            val item = if (isProviderTreeRoot(ref.value)) staging.stageTree(ref.value, remaining) else staging.stageDocument(ref.value, remaining)
                            staged += item
                            check(item.sourceUri == ref.value && item.bytesCopied <= remaining && item.grant?.read == true && staging.hasPersistedReadGrant(ref.value) && staging.validateStagedSource(item.leaseId, item.stagedPath, item.leaseExpiresAtEpochMillis)) { "Provider grant or staging lease changed." }
                            remaining -= item.bytesCopied
                            resolved[ref.value] = buildJsonObject { put("path", File(item.stagedPath).canonicalPath) }
                        }
                    }
                    // Check all grants, leases and volume identities again after potentially slow staging.
                    val refreshed = if (refs.any { !it.provider }) freshCatalog() else emptyList()
                    refs.filterNot { it.provider }.forEach { ref ->
                        val live = SavedStoragePolicy.resolveVolume(ref, refreshed)
                        check((resolved.getValue(ref.value)["path"] as JsonPrimitive).content == live.path && (resolved.getValue(ref.value)["root"] as JsonPrimitive).content == live.root) { "Saved volume changed while preparing the job." }
                    }
                    staged.forEach { check(staging.hasPersistedReadGrant(it.sourceUri) && staging.validateStagedSource(it.leaseId, it.stagedPath, it.leaseExpiresAtEpochMillis)) { "Provider source lease or grant was lost." } }
                    session.checkpoint()
                    request.copy(payload = JsonObject((request.payload - "repository_ref") + mapOf("expected_revision" to JsonPrimitive(job.revision), SavedStoragePolicy.RESOLUTIONS to JsonObject(resolved))))
                }
                synchronized(session) {
                    session.preparation = child
                    if (session.cancelled) child.cancel() else child.start()
                }
                child.await()
            }
            synchronized(session) { session.checkpoint(); session.phase = Phase.Executing }
            val engineRaw = if (SavedStoragePolicy.RESOLUTIONS !in prepared.payload) delegate.executeJson(BridgeJson.encodeRequest(prepared)) else delegate.executeWithStorageReview(BridgeJson.encodeRequest(prepared)) {
                session.checkpoint()
                reviewedJob?.let { BkxVolumeBackupTrigger.requireAuthorized(request.requestId, it) }
                val resolutions = prepared.payload.getValue(SavedStoragePolicy.RESOLUTIONS) as JsonObject
                val volumes = reviewedRefs.filterNot { it.provider }
                if (volumes.isNotEmpty()) {
                    val live = freshCatalog()
                    volumes.forEach { ref ->
                        val row = resolutions.getValue(ref.value) as JsonObject
                        val mount = SavedStoragePolicy.resolveVolume(ref, live)
                        check((row["root"] as JsonPrimitive).content == mount.root && (row["path"] as JsonPrimitive).content == mount.path) { "Saved volume changed after native preflight." }
                    }
                }
                staged.forEach { check(staging.hasPersistedReadGrant(it.sourceUri) && staging.validateStagedSource(it.leaseId, it.stagedPath, it.leaseExpiresAtEpochMillis)) { "Saved provider source permission or lease changed after native preflight." } }
                output?.let { selection ->
                    if (request.operation == "jobs.run") {
                        check(destinationPort.claim(selection)) { "Saved provider output grant or lease was lost after native preflight." }
                        claimed = true
                    } else check(destinationPort.ready(selection)) { "Saved provider output grant or lease was lost after native preflight." }
                }
                session.checkpoint()
            }
            val engine = BridgeJson.parseFinalResult(engineRaw, request.requestId)
            val selection = output
            result = if (selection != null && request.operation == "jobs.run") {
                if (engine.status != BridgeResultStatus.Success) engine.copy(artifacts = emptyList()) else {
                    reviewedJob?.let { BkxVolumeBackupTrigger.requireAuthorized(request.requestId, it) }
                    synchronized(session) { session.checkpoint(); session.phase = Phase.Publishing }
                    val artifact = engine.artifacts.single()
                    check(artifact.label == "backup_archive" && artifact.metadata["saf_stage_only"] == "true") { "Native engine did not return an explicitly staged archive." }
                    val published = destinationPort.publish(selection, artifact.path, requireNotNull(artifact.sha256), {
                        session.checkpoint()
                        BkxVolumeBackupTrigger.requireClaimPresent(request.requestId)
                    }) {
                        synchronized(session) {
                            session.checkpoint()
                            // Presence alone is not proof that the original volume and job
                            // survived a long SAF publication. Recheck at the commit boundary.
                            reviewedJob?.let { BkxVolumeBackupTrigger.requireAuthorized(request.requestId, it) }
                            BkxVolumeBackupTrigger.requireClaimPresent(request.requestId)
                            session.phase = Phase.Committed
                        }
                    }
                    engine.copy(summary = "Saved backup published and reopened successfully.", artifacts = published.parts.map { part ->
                        BridgeArtifact(label = "backup_archive", path = part.uri, sha256 = part.sha256, sizeBytes = part.size,
                            metadata = mapOf("display_name" to part.name, "provider_folder" to published.folderName, "logical_sha256" to published.logicalSha256, "access_route" to "SAF"))
                    })
                }
            } else { synchronized(session) { session.phase = Phase.Committed }; engine }
        } catch (error: CancellationException) {
            if (!synchronized(session) { session.cancelled }) throw error
            result = cancelled(request)
        } catch (_: ProviderPublicationCancelled) {
            result = cancelled(request)
        } catch (error: Exception) {
            val message = error.message ?: "Saved storage is unavailable. Edit the job and reselect its storage."
            result = BridgeResultEnvelope(request.protocolVersion, request.requestId, BridgeResultStatus.Failure, message,
                errors = listOf(BridgeError(if (error is ProviderPublicationException && !error.cleanupComplete) "saf_cleanup_unproven" else "saved_storage_unavailable", message, "Inspect the saved job, grants and removable storage; no automatic replay was performed.")))
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                staged.asReversed().forEach { if (!runCatching { staging.releaseStagingLease(it.leaseId) }.getOrDefault(false)) cleanupErrors += BridgeError("saved_storage_cleanup_pending", "A provider input lease requires cleanup review.") }
                output?.let { if (!runCatching { if (claimed) destinationPort.release(it) else destinationPort.discard(it) }.getOrDefault(false)) cleanupErrors += BridgeError("saf_staging_cleanup_failed", "Private output staging was retained for recovery review.") }
            }
            synchronized(session) { session.phase = Phase.Finished }
            remember(request.requestId)
            sessions.remove(request.requestId, session)
        }
        val terminal = requireNotNull(result)
        return BridgeJson.json.encodeToString(BridgeResultEnvelope.serializer(), terminal.copy(errors = terminal.errors + cleanupErrors))
    }

    override suspend fun cancelJson(requestId: String): String {
        val session = sessions[requestId] ?: return if (wasCompleted(requestId)) acknowledgement(requestId, false) else delegate.cancelJson(requestId)
        val phase = synchronized(session) {
            if (session.phase in setOf(Phase.Committed, Phase.Finished)) return acknowledgement(requestId, false)
            session.cancelled = true
            if (session.phase == Phase.Preparing) session.preparation?.cancel()
            session.phase
        }
        return if (phase == Phase.Executing) delegate.cancelJson(requestId) else acknowledgement(requestId, true)
    }

    private fun cancelled(request: BridgeRequestEnvelope) = BridgeResultEnvelope(request.protocolVersion, request.requestId, BridgeResultStatus.Cancelled, "Saved storage operation cancelled.")
    private fun acknowledgement(id: String, accepted: Boolean) = BridgeJson.json.encodeToString(BridgeResultEnvelope.serializer(), BridgeResultEnvelope(BridgeJson.SUPPORTED_PROTOCOL_VERSION, id, if (accepted) BridgeResultStatus.Success else BridgeResultStatus.Failure, if (accepted) "Cancellation accepted." else "Saved storage operation is already complete."))
}
