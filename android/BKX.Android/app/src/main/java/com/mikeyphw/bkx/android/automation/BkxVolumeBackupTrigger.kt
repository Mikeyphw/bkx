package com.mikeyphw.bkx.android.automation

import android.app.job.JobParameters
import android.content.Context
import com.mikeyphw.bkx.android.app.di.DefaultBackendGraph
import com.mikeyphw.bkx.android.app.runtime.BkxApplicationRuntimePhase
import com.mikeyphw.bkx.android.app.runtime.BkxOperationCoordinator
import com.mikeyphw.bkx.android.app.runtime.BkxStartupIngress
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.SavedStoragePolicy
import com.mikeyphw.bkx.android.core.files.SavedStorageReference
import com.mikeyphw.bkx.android.core.files.VolumeAttachment
import com.mikeyphw.bkx.android.core.files.VolumeBackupBinding
import com.mikeyphw.bkx.android.core.files.VolumeBackupTrigger
import com.mikeyphw.bkx.android.core.files.VolumeTriggerPhase
import com.mikeyphw.bkx.android.core.files.VolumeTriggerRule
import com.mikeyphw.bkx.android.core.jobs.SavedJob
import com.mikeyphw.bkx.android.core.jobs.SavedJobRequestBuilder
import com.mikeyphw.bkx.android.storage.AndroidStorageAccessManager
import com.mikeyphw.bkx.android.storage.AndroidVolumeAttachment
import com.mikeyphw.bkx.android.storage.AndroidVolumeMediaReceiver
import com.mikeyphw.bkx.android.storage.AndroidVolumeJobService
import com.mikeyphw.bkx.android.storage.AndroidVolumeTriggerScheduler
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus

/** Only explicitly authorized non-destructive portable archive backups are eligible. */
internal object BkxVolumeBackupTrigger {
    private const val REQUEST_PREFIX = "volume-backup-"
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val guards = ConcurrentHashMap<String, (SavedJob) -> Boolean>()
    private data class ActiveAttempt(val token: String, val worker: Job, val stopped: AtomicBoolean)
    private val active = ConcurrentHashMap<Int, ActiveAttempt>()

    private fun refs(job: SavedJob): List<SavedStorageReference> {
        require(job.enabled && job.operation.operation == "backup.create") { "Only enabled portable archive backup jobs support volume triggers." }
        val p = job.operation.parameters
        require((p["dry_run"] as? JsonPrimitive)?.booleanOrNull != true)
        val sources = (p["sources"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.contentOrNull ?: error("Invalid source") }.orEmpty()
        val destination = (p["destination"] as? JsonPrimitive)?.contentOrNull ?: error("Missing destination")
        require(sources.isNotEmpty())
        (sources + destination).forEach(SavedStoragePolicy::requirePersistablePath)
        return SavedStoragePolicy.references(job.operation.operation, sources, destination, null)
    }

    fun choices(job: SavedJob): List<String> = runCatching { refs(job).mapNotNull { it.uuid }.distinct().sorted() }.getOrDefault(emptyList())
    private fun binding(job: SavedJob, uuid: String): VolumeBackupBinding? = runCatching {
        require(uuid in choices(job))
        val bytes = BridgeJson.json.encodeToString(SavedJob.serializer(), job).toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        VolumeBackupBinding(job.jobId, job.revision, digest, uuid)
    }.getOrNull()

    private fun currentJob(context: Context, id: String) = BkxSavedJobScheduler.readJobs(context).singleOrNull { it.jobId == id }
    private fun observe(context: Context, job: SavedJob, uuid: String): VolumeAttachment? = runCatching {
        val references = refs(job)
        val catalog = AndroidStorageAccessManager(context).discoverEndpointCapabilities(rootAvailable = false)
        val platform = AndroidVolumeAttachment(context)
        // All durable refs must be available; never acquire grants or root on an event.
        for (ref in references) {
            if (ref.provider) {
                val grant = context.contentResolver.persistedUriPermissions.singleOrNull { it.uri.toString() == ref.value }
                if (grant == null || !grant.isReadPermission || (ref.destination && !grant.isWritePermission)) return null
            } else {
                val resolution = SavedStoragePolicy.resolveVolume(ref, catalog)
                val f = java.io.File(resolution.path)
                if (!f.exists() || f.canonicalPath != resolution.path || (ref.destination && (!f.isDirectory || !f.canWrite())) || !f.canRead()) return null
                if (platform.observe(requireNotNull(ref.uuid), catalog, ref.destination) == null) return null
            }
        }
        platform.observe(uuid, catalog, references.any { it.uuid == uuid && it.destination })
    }.getOrNull()

    fun matches(job: SavedJob, rule: VolumeTriggerRule): Boolean = binding(job, rule.binding.uuid) == rule.binding
    fun rule(context: Context, jobId: String): VolumeTriggerRule? = VolumeTriggerStore(context).list().singleOrNull { it.binding.jobId == jobId }
    fun enable(context: Context, job: SavedJob, uuid: String) {
        val current = requireNotNull(currentJob(context, job.jobId)) { "Saved job is unavailable." }
        val expected = requireNotNull(binding(job, uuid)) { "Select a saved removable-volume identity." }
        check(binding(current, uuid) == expected) { "Saved job changed; refresh before enabling." }
        val mount = requireNotNull(observe(context, current, uuid)) { "Connect the authorized volume and verify its saved paths and grants first." }
        VolumeTriggerStore(context).enable(expected, mount)
    }
    fun disable(context: Context, jobId: String) {
        val current = rule(context, jobId) ?: return
        check(active[current.schedulerId] == null) { "A backup is still being observed; wait for its result and review run history." }
        val removed = VolumeTriggerStore(context).disable(jobId) ?: return
        AndroidVolumeTriggerScheduler.cancel(context, removed.schedulerId)
        if (removed.phase == VolumeTriggerPhase.Running) cancel(context, removed)
    }

    // An app-owned capability, not an intent extra. The same saved-storage gateway
    // checks it before staging and again at the final native preflight boundary.
    fun requireAuthorized(requestId: String, job: SavedJob) {
        if (requestId.startsWith(REQUEST_PREFIX)) check(guards[requestId]?.invoke(job) == true) { "Volume backup authorization is no longer current." }
    }
    fun requireClaimPresent(requestId: String) {
        if (requestId.startsWith(REQUEST_PREFIX)) check(guards.containsKey(requestId)) { "Volume backup claim was withdrawn." }
    }
    private fun requestId(token: String) = REQUEST_PREFIX + token

    fun event(context: Context, mounted: Boolean, root: String) {
        if (RemovableVolumePolicy.publicRoot(root) != root) return
        val store = VolumeTriggerStore(context)
        val deadline = AndroidVolumeTriggerScheduler.elapsed() + 7_000
        for (rule in store.list()) {
            if (AndroidVolumeTriggerScheduler.elapsed() > deadline) return
            if (mounted) {
                if (rule.phase != VolumeTriggerPhase.Armed) continue
                val job = currentJob(context, rule.binding.jobId) ?: continue
                if (binding(job, rule.binding.uuid) != rule.binding) continue
                val observed = observe(context, job, rule.binding.uuid) ?: continue
                val token = UUID.randomUUID().toString().replace("-", "")
                val next = store.transition(rule.schedulerId) { VolumeBackupTrigger.mounted(it, root, observed, token, AndroidVolumeTriggerScheduler.elapsed()) }
                if (next?.phase != VolumeTriggerPhase.Queued || next.token != token) continue
                if (!runCatching { AndroidVolumeTriggerScheduler.schedule(context, BkxVolumeBackupJobService::class.java, next.schedulerId, token) }.getOrDefault(false)) {
                    store.transition(next.schedulerId) { VolumeBackupTrigger.finish(it, token, false) }
                }
            } else {
                if (rule.attachment?.root != root) continue
                val absent = AndroidVolumeAttachment(context).absent(rule.binding.uuid, root)
                val next = store.transition(rule.schedulerId) { VolumeBackupTrigger.removed(it, root, absent) } ?: continue
                if (next.phase == VolumeTriggerPhase.Armed || next.phase == VolumeTriggerPhase.Interrupted) {
                    AndroidVolumeTriggerScheduler.cancel(context, next.schedulerId)
                    if (next.phase == VolumeTriggerPhase.Interrupted) cancel(context, next)
                }
            }
        }
    }

    fun launch(service: BkxVolumeBackupJobService, params: JobParameters): Boolean {
        val token = AndroidVolumeTriggerScheduler.token(params) ?: return false
        val context = service.applicationContext ?: service
        val stopped = AtomicBoolean(false)
        val task = ioScope.launch(start = CoroutineStart.LAZY) worker@ {
            val store = VolumeTriggerStore(context)
            val id = requestId(token)
            var claimed = false
            var success = false
            try {
                val runtime = DefaultBackendGraph.applicationRuntime(context).awaitReadyForExecution(BkxStartupIngress.ScheduledJob)
                if (runtime.phase != BkxApplicationRuntimePhase.Ready) return@worker
                val rule = store.list().singleOrNull { it.schedulerId == params.jobId } ?: return@worker
                val job = currentJob(context, rule.binding.jobId) ?: return@worker
                val current = binding(job, rule.binding.uuid)
                val mount = observe(context, job, rule.binding.uuid)
                if (stopped.get()) return@worker
                val claim = store.transition(params.jobId) { VolumeBackupTrigger.claim(it, token, current, mount, AndroidVolumeTriggerScheduler.elapsed()) } ?: return@worker
                claimed = true
                guards[id] = { live ->
                    val saved = store.list().singleOrNull { it.schedulerId == params.jobId }
                    !stopped.get() && saved?.phase == VolumeTriggerPhase.Running && saved.token == token && saved.attachment == claim.attachment &&
                        binding(live, claim.binding.uuid) == claim.binding &&
                        currentJob(context, live.jobId)?.let { binding(it, claim.binding.uuid) } == claim.binding &&
                        observe(context, live, claim.binding.uuid) == claim.attachment
                }
                requireAuthorized(id, job)
                val request = SavedJobRequestBuilder.run(id, job.jobId).let { req -> req.copy(payload = buildJsonObject {
                    req.payload.forEach { (key, value) -> put(key, value) }
                    put("expected_revision", claim.binding.revision)
                }) }
                val outcome = DefaultBackendGraph.operationCoordinator(context).execute(request, recordInHistory = true, manageForeground = false)
                success = outcome is BkxOperationCoordinator.OperationOutcome.Completed && outcome.result.status == BridgeResultStatus.Success && outcome.result.errors.isEmpty()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The durable record remains interrupted; details stay in the normal operation history.
            } finally {
                guards.remove(id)
                // No automatic retries: even a refused or interrupted attempt is consumed.
                withContext(NonCancellable) {
                    runCatching { store.transition(params.jobId) { VolumeBackupTrigger.finish(it, token, claimed && success) } }
                    withContext(Dispatchers.Main) {
                        active.remove(params.jobId)
                        if (!stopped.get()) service.finishVolumeJob(params)
                    }
                }
            }
        }
        if (active.putIfAbsent(params.jobId, ActiveAttempt(token, task, stopped)) != null) { task.cancel(); return false }
        task.start()
        return true
    }

    fun stop(context: Context, params: JobParameters) {
        val token = AndroidVolumeTriggerScheduler.token(params) ?: return
        active[params.jobId]?.takeIf { it.token == token }?.stopped?.set(true)
        guards.remove(requestId(token))
        val rule = runCatching { VolumeTriggerStore(context).list().singleOrNull { it.schedulerId == params.jobId && it.token == token } }.getOrNull() ?: return
        runCatching { VolumeTriggerStore(context).transition(params.jobId) { VolumeBackupTrigger.finish(it, token, false) } }
        cancel(context, rule)
    }
    private fun cancel(context: Context, rule: VolumeTriggerRule) {
        val token = rule.token ?: return
        guards.remove(requestId(token))
        ioScope.launch {
            runCatching { DefaultBackendGraph.operationCoordinator(context).cancel(requestId(token), "volume-cancel-$token", manageForeground = false) }
        }
        // The coordinator owns the execution; cancellation is requested, never
        // assumed complete. Keep its coroutine observing the actual outcome.
    }
}

/** Manifest receiver accepts only the framework-owned protected media ingress. */
class BkxVolumeBackupReceiver : AndroidVolumeMediaReceiver() {
    override fun handleVolumeEvent(context: Context, mounted: Boolean, root: String) = BkxVolumeBackupTrigger.event(context, mounted, root)
}

class BkxVolumeBackupJobService : AndroidVolumeJobService() {
    override fun startVolumeJob(params: JobParameters): Boolean = BkxVolumeBackupTrigger.launch(this, params)
    override fun stopVolumeJob(params: JobParameters) = BkxVolumeBackupTrigger.stop(applicationContext, params)
}
