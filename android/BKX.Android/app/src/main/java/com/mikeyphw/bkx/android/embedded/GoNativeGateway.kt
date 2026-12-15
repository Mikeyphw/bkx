package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.core.files.payload
import android.content.Context
import com.mikeyphw.bkx.android.BuildConfig
import android.os.Build
import android.os.CancellationSignal
import android.net.Uri
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.files.ProviderStagingPort
import com.mikeyphw.bkx.android.core.files.ProviderDescriptorOffer
import com.mikeyphw.bkx.android.core.files.providerDocumentRefs
import com.mikeyphw.bkx.android.files.AndroidProviderDescriptorSender
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.mikeyphw.bkx.android.core.state.BkxControlPlaneRoot
import com.mikeyphw.bkx.android.core.state.BkxControlPlaneRootResolver
import com.mikeyphw.bkx.android.core.state.BkxSharedStateContract
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Persistent app-owned Go runtime transport.
 *
 * The generated executable is launched directly from ApplicationInfo.nativeLibraryDir.
 * No shell is involved. The concurrent protocol lets progress/cancel requests run while
 * an execute request is still active inside the same Go process.
 */
class GoNativeGateway(
    context: Context,
    private val stateNamespace: String = LOCAL_STATE_NAMESPACE,
    private val providerStaging: ProviderStagingPort? = null,
) : AvailableEmbeddedRuntimeGateway {
    private val appContext = context.applicationContext ?: context

    init {
        require(stateNamespace in ALLOWED_STATE_NAMESPACES) { "Unsupported BKX Go runtime state namespace." }
    }
    private val stateLock = Any()
    private val writeLock = Any()
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<String, PendingCommand>()
    private val providerTransfers = ConcurrentHashMap<String, CancellationSignal>()
    private val requestBindings = RuntimeRequestBindings()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var sessionStateRoot: String? = null
    @Volatile private var sessionId: Long = 0L

    override fun isAvailable(): Boolean =
        Build.SUPPORTED_ABIS.any { it == ABI } && runtimeFile().let { it.isFile && it.canExecute() }

    override suspend fun readinessJson(): String = request("readiness", invalidateOnFailure = false)

    override suspend fun executeJson(requestJson: String): String = executeCancellableJson(requestJson) { false }

    override suspend fun executeCancellableJson(requestJson: String, superseded: () -> Boolean): String {
        val envelope = BridgeJson.json.decodeFromString<BridgeRequestEnvelope>(requestJson)
        val entry = requestBindings.register(envelope.requestId)
        fun stopped() = entry.cancelled || superseded()
        fun cancelledResult() = BridgeJson.json.encodeToString(BridgeResultEnvelope(envelope.protocolVersion, envelope.requestId, BridgeResultStatus.Cancelled, "Operation cancelled before runtime dispatch."))
        try {
            if (stopped()) return cancelledResult()
            val session = withContext(Dispatchers.IO) { ensureSession() }
            val refs = providerDocumentRefs(envelope.operation, envelope.payload)
            if (refs.isEmpty()) {
                if (!requestBindings.bind(entry, session.id, superseded)) return cancelledResult()
                // A bound request must be dispatched to consume any cancellation
                // recorded before its native execute command arrives.
                val isolated = RuntimeRequestFailurePolicy.preserveSharedRuntime(envelope.operation,
                    (envelope.payload["operation"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
                try {
                    return request("execute", requestJson = requestJson, timeoutMillis = EXECUTE_TIMEOUT_MS,
                        requiredSession = session.id, invalidateOnFailure = !isolated)
                } catch (error: Exception) {
                    if (isolated) withContext(NonCancellable) {
                        // A write may already have reached the original runtime; never reconnect
                        // or terminate that shared process merely because this request failed.
                        runCatching { request("cancel", envelope.requestId, timeoutMillis = CANCEL_TIMEOUT_MS,
                            requiredSession = session.id, invalidateOnFailure = false) }
                    }
                    throw error
                }
            }
            check(stateNamespace == LOCAL_STATE_NAMESPACE && providerStaging != null) { "Provider descriptors require the app-owned engine." }
            val signal = CancellationSignal()
            check(providerTransfers.putIfAbsent(envelope.requestId, signal) == null) { "Provider request already in progress." }
            try {
                for (ref in refs) {
                    if (stopped()) return cancelledResult()
                    signal.throwIfCanceled()
                    val selected = providerStaging.lookupStreamingDocument(ref.id)
                    check(selected != null && selected.ref == ref) { "Provider selection expired. Pick the document again." }
                    val offerRequest = buildJsonObject { put("operation", envelope.operation); put("ref", ref.payload()) }.toString()
                    val raw = request("provider.offer", envelope.requestId, offerRequest, requiredSession = session.id, invalidateOnFailure = false)
                    val json = BridgeJson.json.parseToJsonElement(raw).jsonObject
                    val offer = ProviderDescriptorOffer(json.getValue("socket_name").jsonPrimitive.content, json.getValue("nonce").jsonPrimitive.content)
                    if (stopped()) return cancelledResult()
                    val result = sendProvider(selected.uri, offer, ref.size, signal)
                    check(result is AndroidProviderDescriptorSender.Result.Transferred && result.size == ref.size) { "Provider no longer exposes the selected seekable document. Stage or pick it again." }
                }
                signal.throwIfCanceled()
                if (!requestBindings.bind(entry, session.id, superseded)) return cancelledResult()
                return request("execute", requestJson = requestJson, timeoutMillis = EXECUTE_TIMEOUT_MS, requiredSession = session.id)
            } catch (error: Exception) {
                if (error is CancellationException || (!signal.isCanceled && !stopped())) throw error
                return cancelledResult()
            } finally {
                providerTransfers.remove(envelope.requestId, signal)
                withContext(NonCancellable) {
                    runCatching { request("provider.release", envelope.requestId, requiredSession = session.id, invalidateOnFailure = false) }
                }
            }
        } finally {
            requestBindings.finish(entry)
        }
    }

    private suspend fun sendProvider(uri: String, offer: ProviderDescriptorOffer, size: Long, signal: CancellationSignal): AndroidProviderDescriptorSender.Result =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    val result = AndroidProviderDescriptorSender(appContext.contentResolver).sendDocument(Uri.parse(uri), offer, size, signal)
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }

    override suspend fun progressJson(requestId: String): String {
        val bound = requestBindings.activeSession(requestId) ?: return "null"
        return request("progress", requestId = requestId, timeoutMillis = PROGRESS_TIMEOUT_MS, invalidateOnFailure = false, requiredSession = bound)
    }

    override suspend fun cancelJson(requestId: String): String {
        com.mikeyphw.bkx.android.core.bridge.BridgeRequestIdPolicy.requireValid(requestId)
        val cancellation = requestBindings.cancel(requestId)
        withContext(Dispatchers.IO) { providerTransfers[requestId]?.cancel() }
        if (cancellation is RuntimeRequestBindings.Cancellation.Bound) {
            // Never start a replacement process to deliver a cancellation for an old one.
            return request("cancel", requestId = requestId, timeoutMillis = CANCEL_TIMEOUT_MS, invalidateOnFailure = false, requiredSession = cancellation.session)
        }
        val accepted = cancellation != RuntimeRequestBindings.Cancellation.Capacity
        return BridgeJson.json.encodeToString(BridgeResultEnvelope(BridgeJson.SUPPORTED_PROTOCOL_VERSION, requestId,
            if (accepted) BridgeResultStatus.Success else BridgeResultStatus.Failure,
            if (accepted) "Cancellation recorded or request already finished." else "Early cancellation capacity exhausted; request not acknowledged."))
    }

    private suspend fun request(
        entrypoint: String,
        requestId: String? = null,
        requestJson: String? = null,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        invalidateOnFailure: Boolean = true,
        requiredSession: Long? = null,
    ): String = withContext(Dispatchers.IO) {
        check(isAvailable()) { "Generated BKX Go runtime is unavailable for this ABI." }
        val session = if (requiredSession == null) ensureSession() else synchronized(stateLock) {
            check(sessionId == requiredSession && process?.let(::isAlive) == true && writer != null) { "Bound runtime session ended; do not replay the request." }
            SessionHandle(requiredSession, requireNotNull(writer))
        }
        val commandId = "android-${sequence.incrementAndGet()}"
        val deferred = CompletableDeferred<String>()
        val pendingCommand = PendingCommand(session.id, entrypoint, deferred)
        pending[commandId] = pendingCommand
        try {
            val command = GoNativeSessionWire.command(commandId, entrypoint, requestId, requestJson)
            synchronized(writeLock) {
                session.writer.write(command)
                session.writer.newLine()
                session.writer.flush()
            }
            val rawReply = withTimeout(timeoutMillis) { deferred.await() }
            GoNativeSessionWire.reply(rawReply, commandId).toString()
        } catch (error: Throwable) {
            if (invalidateOnFailure) {
                invalidateSession(error, session.id)
            }
            throw error
        } finally {
            pending.remove(commandId, pendingCommand)
        }
    }

    private fun ensureSession(): SessionHandle = synchronized(stateLock) {
        val desiredStateRoot = desiredStateRoot()
        val current = process
        val currentWriter = writer
        if (current != null && isAlive(current) && currentWriter != null && sessionStateRoot == desiredStateRoot.absolutePath) {
            return@synchronized SessionHandle(sessionId, currentWriter)
        }
        if (current != null) {
            closeCurrentSessionLocked(current, IllegalStateException("BKX Go runtime session replaced."))
        }

        val home = appContext.filesDir.resolve("bkx/$stateNamespace/home").apply { mkdirs() }
        val tmp = appContext.cacheDir.resolve("bkx-$stateNamespace-tmp").apply { mkdirs() }
        val state = appContext.filesDir.resolve("bkx/$stateNamespace").apply { mkdirs() }
        val stderr = state.resolve("runtime.stderr.log")
        runCatching { stderr.writeText("", Charsets.UTF_8) }
        val legacyRunHistory = state.resolve("runs.jsonl")
        val runHistory = desiredStateRoot.resolve("runs").resolve("runs.jsonl")
        val builder = ProcessBuilder(
            runtimeFile().absolutePath,
            "android-runtime",
            "bridge-session",
            runHistory.absolutePath,
        ).directory(home)
        builder.environment()["HOME"] = home.absolutePath
        builder.environment()["TMPDIR"] = tmp.absolutePath
        builder.environment()[BkxSharedStateContract.ENVIRONMENT] = desiredStateRoot.absolutePath
        builder.environment()["BKX_LEGACY_RUN_HISTORY"] = legacyRunHistory.absolutePath
        val rcloneConfig = appContext.filesDir.resolve("bkx/rclone/rclone.conf").also { it.parentFile?.mkdirs() }
        // Intentionally pass the absolute *packaged* path even in Lite where it
        // does not exist. The Go resolver must fail closed, not search ambient PATH.
        builder.environment()["BKX_RCLONE_PATH"] = rcloneRuntimeFile().absolutePath
        builder.environment()["BKX_RCLONE_CONFIG"] = rcloneConfig.absolutePath
        val started = launchPackagedGoRuntime(builder, home)
        val startedWriter = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
        val newSessionId = sessionId + 1L
        process = started
        writer = startedWriter
        sessionStateRoot = desiredStateRoot.absolutePath
        sessionId = newSessionId
        startErrorReader(started, stderr)
        startReader(started, newSessionId, stderr)
        SessionHandle(newSessionId, startedWriter)
    }

    /**
     * The Go ELF is an app-packaged executable, not a JNI library. Android may
     * report ENOENT for a present executable when its PT_INTERP resolution fails.
     * Prefer normal execve. Only if execve reports ENOENT for an existing,
     * executable app-owned ELF, try the fixed Android linker (no shell, no PATH,
     * no copying binaries to Android app_data_file, no root escalation).
     *
     * Both branches inherit the identical state/environment/working directory.
     * If neither launches, fail closed with a bounded and useful diagnostic.
     */
    private fun launchPackagedGoRuntime(primary: ProcessBuilder, home: File): Process {
        val binary = runtimeFile()
        check(binary.isFile && binary.canExecute()) {
            "BKX Go executable is not extracted or not executable in Android nativeLibraryDir. " +
                "Reinstall a verified Embedded/Lite APK with native extraction enabled."
        }
        check(home.isDirectory && home.canRead()) {
            "BKX Go runtime home is unavailable; cannot launch a process with a missing working directory."
        }
        return try {
            primary.start()
        } catch (directError: IOException) {
            val missing = directError.message?.contains("error=2") == true
            val linker = File("/system/bin/linker64")
            if (!missing || !binary.isFile || !binary.canExecute() ||
                !home.isDirectory || !linker.isFile || !linker.canExecute()
            ) {
                throw IOException(
                    "BKX Go runtime could not launch from extracted nativeLibraryDir " +
                        "(binaryPresent=${binary.isFile}, binaryExecutable=${binary.canExecute()}, " +
                        "homePresent=${home.isDirectory}, androidLinkerPresent=${linker.isFile}).",
                    directError,
                )
            }
            // Keep the exact CLI and environment; substitute only the fixed linker.
            val wrapped = ProcessBuilder(
                listOf(linker.absolutePath) + primary.command(),
            ).directory(home)
            wrapped.environment().putAll(primary.environment())
            try {
                wrapped.start()
            } catch (linkerError: IOException) {
                linkerError.addSuppressed(directError)
                throw IOException(
                    "BKX Go runtime failed direct and system-linker launches; " +
                        "verify packaged ELF PT_INTERP, Android native extraction, and app UID execution.",
                    linkerError,
                )
            }
        }
    }

    private fun startReader(started: Process, readerSessionId: Long, stderrLog: File) {
        Thread({
            try {
                started.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val id = runCatching {
                            kotlinx.serialization.json.Json.parseToJsonElement(line)
                                .jsonObject["id"]?.jsonPrimitive?.content
                        }.getOrNull()
                        if (id != null) pending[id]?.takeIf { it.sessionId == readerSessionId }?.deferred?.complete(line)
                    }
                }
                if (isAlive(started)) started.destroy()
                completePendingForSession(readerSessionId, runtimeExitError(started, stderrLog))
            } catch (error: Throwable) {
                completePendingForSession(readerSessionId, error)
            } finally {
                synchronized(stateLock) {
                    if (process === started && sessionId == readerSessionId) {
                        process = null
                        writer = null
                        sessionStateRoot = null
                    }
                }
            }
        }, "bkx-go-runtime-reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun startErrorReader(started: Process, logFile: File) {
        Thread({
            runCatching {
                started.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> appendBoundedRuntimeLog(logFile, line) }
                }
            }
        }, "bkx-go-runtime-stderr").apply {
            isDaemon = true
            start()
        }
    }

    private fun isAlive(candidate: Process): Boolean = try {
        candidate.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun invalidateSession(error: Throwable, expectedSessionId: Long) = synchronized(stateLock) {
        if (sessionId != expectedSessionId) return@synchronized
        process?.let { closeCurrentSessionLocked(it, error) }
        writer = null
        process = null
        sessionStateRoot = null
    }

    private fun closeCurrentSessionLocked(current: Process, error: Throwable) {
        val closingSession = sessionId
        writer = null
        current.destroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!current.waitFor(SESSION_SHUTDOWN_GRACE_MS, TimeUnit.MILLISECONDS)) {
                current.destroyForcibly()
                current.waitFor(SESSION_SHUTDOWN_FORCE_MS, TimeUnit.MILLISECONDS)
            }
        } else if (!waitForLegacyProcess(current, SESSION_SHUTDOWN_GRACE_MS)) {
            // API 24-25 has no timed wait or destroyForcibly. Calling destroy again is
            // harmless, and bounded polling keeps session replacement from hanging.
            current.destroy()
            waitForLegacyProcess(current, SESSION_SHUTDOWN_FORCE_MS)
        }
        process = null
        sessionStateRoot = null
        completePendingForSession(closingSession, error)
    }

    private fun waitForLegacyProcess(candidate: Process, timeoutMillis: Long): Boolean {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (isAlive(candidate) && System.nanoTime() < deadlineNanos) {
            try {
                Thread.sleep(LEGACY_PROCESS_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isAlive(candidate)
            }
        }
        return !isAlive(candidate)
    }

    private fun runtimeExitError(candidate: Process, stderrLog: File): IllegalStateException {
        // stderr is drained on a sibling thread, so allow a tiny bounded window for the
        // final diagnostic lines to reach disk after stdout reaches EOF.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STDERR_DRAIN_GRACE_MS)
        while (isAlive(candidate) && System.nanoTime() < deadline) Thread.yield()
        val exitCode = runCatching { candidate.exitValue() }.getOrNull()
        val stderrTail = runCatching {
            stderrLog.takeIf { it.isFile }?.readText(Charsets.UTF_8)
                ?.takeLast(MAX_STDERR_DIAGNOSTIC_CHARS)
                ?.trim()
        }.getOrNull().orEmpty()
        val detail = buildString {
            append("BKX Go runtime session ended")
            if (exitCode != null) append(" (exit code ").append(exitCode).append(')')
            append('.')
            if (stderrTail.isNotBlank()) append(" Runtime stderr: ").append(stderrTail)
            else append(" No runtime stderr was emitted.")
        }
        return IllegalStateException(detail)
    }

    private fun completePendingForSession(closingSession: Long, error: Throwable) {
        pending.values
            .filter { it.sessionId == closingSession }
            .forEach { pendingCommand -> pendingCommand.deferred.completeExceptionally(error) }
    }

    private fun failPending(error: Throwable) {
        pending.values.forEach { pendingCommand -> pendingCommand.deferred.completeExceptionally(error) }
    }

    fun close() = synchronized(stateLock) {
        writer = null
        process?.destroy()
        process = null
        sessionStateRoot = null
        failPending(IllegalStateException("BKX Go runtime session closed."))
    }

    private fun appendBoundedRuntimeLog(logFile: File, line: String) {
        if (logFile.length() > MAX_STDERR_LOG_BYTES) {
            logFile.writeText("[bkx] stderr log rotated after ${MAX_STDERR_LOG_BYTES} bytes\n", Charsets.UTF_8)
        }
        logFile.appendText(line.take(MAX_STDERR_LINE_CHARS) + "\n", Charsets.UTF_8)
    }


    private fun desiredStateRoot(): File = BkxControlPlaneRootResolver.resolve(appContext, stateNamespace)
        .also { root ->
            if (root.source == BkxControlPlaneRoot.Source.Shared) {
                root.directory.mkdirs()
            }
        }
        .directory

    private fun runtimeFile(): File = File(appContext.applicationInfo.nativeLibraryDir, RUNTIME_LIBRARY)
    private fun rcloneRuntimeFile(): File = File(appContext.applicationInfo.nativeLibraryDir, RCLONE_RUNTIME_LIBRARY)

    companion object {
        const val ABI = BuildConfig.BKX_RUNTIME_ABI
        private const val LOCAL_STATE_NAMESPACE = "go-local"
        private const val ROOT_STATE_NAMESPACE = "go-root"
        private val ALLOWED_STATE_NAMESPACES = setOf(LOCAL_STATE_NAMESPACE, ROOT_STATE_NAMESPACE)
        private const val RUNTIME_LIBRARY = "libbkxgo.so"
        private const val RCLONE_RUNTIME_LIBRARY = "libbkxrclone_exec.so"
        private const val DEFAULT_TIMEOUT_MS = 20_000L
        private const val PROGRESS_TIMEOUT_MS = 10_000L
        private const val CANCEL_TIMEOUT_MS = 20_000L
        private const val EXECUTE_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val SESSION_SHUTDOWN_GRACE_MS = 750L
        private const val SESSION_SHUTDOWN_FORCE_MS = 250L
        private const val LEGACY_PROCESS_POLL_MS = 25L
        private const val MAX_STDERR_LOG_BYTES = 512L * 1024L
        private const val MAX_STDERR_LINE_CHARS = 8 * 1024
        private const val MAX_STDERR_DIAGNOSTIC_CHARS = 4 * 1024
        private const val STDERR_DRAIN_GRACE_MS = 100L
    }

    private data class SessionHandle(
        val id: Long,
        val writer: BufferedWriter,
    )

    private data class PendingCommand(
        val sessionId: Long,
        val entrypoint: String,
        val deferred: CompletableDeferred<String>,
    )
}
