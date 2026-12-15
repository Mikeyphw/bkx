package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.core.backend.BackendPort
import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.backend.BackendSubmission
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeProgressEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestFiles
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope
import java.io.File
import java.io.IOException
import com.mikeyphw.bkx.android.core.state.BkxAtomicFilePublisher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

/**
 * In-process BackendPort backed by the canonical protocol-v1 embedded runtime.
 *
 * GO14 uses the packaged Go runtime for every supported Android ABI while preserving the
 * BridgeRequestEnvelope/BridgeResultEnvelope protocol-v1 contract.
 */
class EmbeddedBkxBackend(
    private val gateway: EmbeddedRuntimeGateway,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BackendPort {
    private val listingDispatchLock = Any()
    private val committedListings = mutableSetOf<String>()

    override suspend fun checkReadiness(): BackendReadiness = withContext(ioDispatcher) {
        try {
            val document = BridgeJson.json.decodeFromString<EmbeddedReadinessDocument>(gateway.readinessJson())
            if (document.protocolVersion != BridgeJson.SUPPORTED_PROTOCOL_VERSION) {
                BackendReadiness.UnsupportedProtocol(
                    expected = BridgeJson.SUPPORTED_PROTOCOL_VERSION,
                    actual = document.protocolVersion,
                )
            } else if (document.runtime !in SUPPORTED_RUNTIMES) {
                BackendReadiness.ProbeFailed("Unexpected embedded BKX runtime '${document.runtime}'.")
            } else {
                BackendReadiness.Ready(
                    backendVersion = document.backendVersion,
                    bridgeProtocolVersion = document.protocolVersion,
                    capabilities = document.capabilities,
                    runtime = document.runtime,
                )
            }
        } catch (exc: RootAccessRequiredException) {
            BackendReadiness.RootPermissionRequired
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            BackendReadiness.ProbeFailed("Embedded BKX startup failed: ${exc.message ?: exc::class.java.simpleName}")
        }
    }

    override suspend fun submit(request: BridgeRequestEnvelope, files: BridgeRequestFiles): BackendSubmission =
        submitInternal(request, files, null)

    override suspend fun submitCancellableListing(request: BridgeRequestEnvelope, files: BridgeRequestFiles,
        superseded: () -> Boolean): BackendSubmission {
        require(request.operation == "filesystem.list")
        return submitInternal(request, files, superseded)
    }

    private suspend fun submitInternal(request: BridgeRequestEnvelope, files: BridgeRequestFiles,
        superseded: (() -> Boolean)?): BackendSubmission = withContext(ioDispatcher) {
        require(request.requestId == files.requestId) { "request id must match request file set" }
        fun publishCancelled(readiness: BackendReadiness): BackendSubmission {
            publish(files.requestFilePath, BridgeJson.encodeRequest(request))
            val result = BridgeResultEnvelope(request.protocolVersion, request.requestId,
                com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus.Cancelled, "Directory listing superseded before backend execution.")
            publish(files.resultFilePath, BridgeJson.json.encodeToString(BridgeResultEnvelope.serializer(), result))
            return BackendSubmission(request.requestId, accepted = true, readiness = readiness)
        }
        try {
            if (superseded?.invoke() == true) return@withContext publishCancelled(BackendReadiness.Checking)
            val readiness = checkReadiness()
            if (superseded?.invoke() == true) return@withContext publishCancelled(readiness)
            if (readiness !is BackendReadiness.Ready) return@withContext BackendSubmission(request.requestId, accepted = false, readiness = readiness)
            val requestJson = BridgeJson.encodeRequest(request)
            publish(files.requestFilePath, requestJson)
            // Commit to dispatch under the same lock used by cancelListing. If
            // cancellation wins before this point, no gateway reservation is needed.
            val resultJson = if (superseded == null) gateway.executeJson(requestJson) else {
                val committed = synchronized(listingDispatchLock) {
                    if (superseded()) false else committedListings.add(request.requestId)
                }
                if (!committed) return@withContext publishCancelled(readiness)
                try { gateway.executeCancellableJson(requestJson, superseded) }
                finally { synchronized(listingDispatchLock) { committedListings.remove(request.requestId) } }
            }
            BridgeJson.parseFinalResult(resultJson, expectedRequestId = request.requestId)
            publish(files.resultFilePath, resultJson)
            BackendSubmission(request.requestId, accepted = true, readiness = readiness)
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            BackendSubmission(request.requestId, accepted = false, readiness = BackendReadiness.ProbeFailed(
                "Embedded BKX execution failed before result publication: ${exc.message ?: exc::class.java.simpleName}"))
        }
    }

    override suspend fun cancelListing(requestId: String, cancelFilePath: String): BackendSubmission = withContext(ioDispatcher) {
        if (synchronized(listingDispatchLock) { requestId in committedListings }) {
            return@withContext cancel(requestId, cancelFilePath)
        }
        // The caller's supersession token suppresses the queued submission;
        // don't send unknown IDs to a shared or replacement runtime.
        try {
            publish(cancelFilePath, BridgeJson.encodeCancel(com.mikeyphw.bkx.android.core.bridge.BridgeCancelEnvelope(requestId = requestId)))
            BackendSubmission(requestId, accepted = true, readiness = BackendReadiness.Checking)
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            BackendSubmission(requestId, accepted = false, readiness = BackendReadiness.ProbeFailed("Could not record directory cancellation."))
        }
    }

    override suspend fun progress(requestId: String): BridgeProgressEnvelope? = withContext(ioDispatcher) {
        try {
            BridgeJson.parseProgress(gateway.progressJson(requestId), expectedRequestId = requestId)
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun cancel(requestId: String, cancelFilePath: String): BackendSubmission = withContext(ioDispatcher) {
        // Cancellation belongs to the active request, not the current root preference.
        val readiness = BackendReadiness.Checking
        try {
            val result = gateway.cancelJson(requestId)
            // Validate the cancellation acknowledgement before publishing it.
            val acknowledgement = BridgeJson.parseFinalResult(result, expectedRequestId = requestId)
            publish(cancelFilePath, BridgeJson.encodeCancel(com.mikeyphw.bkx.android.core.bridge.BridgeCancelEnvelope(requestId = requestId)))
            val accepted = acknowledgement.status == com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus.Success
            BackendSubmission(requestId, accepted = accepted, readiness = if (accepted) readiness else BackendReadiness.ProbeFailed(acknowledgement.summary))
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            BackendSubmission(
                requestId = requestId,
                accepted = false,
                readiness = BackendReadiness.ProbeFailed("Embedded cancellation failed: ${exc.message ?: exc::class.java.simpleName}"),
            )
        }
    }

    override suspend fun readFinalResult(rawResult: String): BridgeResultEnvelope =
        BridgeJson.parseFinalResult(rawResult)

    private fun publish(path: String, content: String) {
        val target = File(path)
        val parent = target.parentFile ?: throw IOException("Result path has no parent: $path")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create embedded request directory: ${parent.absolutePath}")
        }
        BkxAtomicFilePublisher.publishText(target, content)
    }

    private companion object {
        val SUPPORTED_RUNTIMES = setOf("go-native-android")
    }
}

@Serializable
private data class EmbeddedReadinessDocument(
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("backend_version") val backendVersion: String,
    val runtime: String,
    @SerialName("python_version") val pythonVersion: String,
    val capabilities: Set<String>,
)
