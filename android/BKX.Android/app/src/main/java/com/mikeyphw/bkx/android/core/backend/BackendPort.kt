package com.mikeyphw.bkx.android.core.backend

import com.mikeyphw.bkx.android.core.bridge.BridgeProgressEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestFiles
import com.mikeyphw.bkx.android.core.bridge.BridgeResultEnvelope

interface BackendPort {
    suspend fun checkReadiness(): BackendReadiness

    suspend fun submit(
        request: BridgeRequestEnvelope,
        files: BridgeRequestFiles,
    ): BackendSubmission

    /** The application-owned listing token remains authoritative across backend readiness. */
    suspend fun submitCancellableListing(request: BridgeRequestEnvelope, files: BridgeRequestFiles,
        superseded: () -> Boolean): BackendSubmission = submit(request, files)

    suspend fun cancelListing(requestId: String, cancelFilePath: String): BackendSubmission = cancel(requestId, cancelFilePath)

    suspend fun progress(requestId: String): BridgeProgressEnvelope?

    suspend fun cancel(requestId: String, cancelFilePath: String): BackendSubmission

    suspend fun readFinalResult(rawResult: String): BridgeResultEnvelope
}

data class BackendSubmission(
    val requestId: String,
    val accepted: Boolean,
    val readiness: BackendReadiness,
)
