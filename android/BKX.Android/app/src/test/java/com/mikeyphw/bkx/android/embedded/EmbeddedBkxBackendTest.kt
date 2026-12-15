package com.mikeyphw.bkx.android.embedded

import com.mikeyphw.bkx.android.core.backend.BackendReadiness
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestFiles
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedBkxBackendTest {
    @Test
    fun readinessMapsGoRuntimeWithoutTermux() = runTest {
        val backend = EmbeddedBkxBackend(FakeGateway(), StandardTestDispatcher(testScheduler))

        val readiness = backend.checkReadiness()

        assertTrue(readiness is BackendReadiness.Ready)
        readiness as BackendReadiness.Ready
        assertEquals("go-native-android", readiness.runtime)
        assertEquals(1, readiness.bridgeProtocolVersion)
        assertTrue("backup.plan" in readiness.capabilities)
        assertTrue(readiness.message.contains("embedded"))
    }


    @Test
    fun readinessRejectsRetiredEmbeddedPythonRuntime() = runTest {
        val gateway = FakeGateway(
            readinessDocument = """{"protocol_version":1,"backend_version":"1.0.0","runtime":"embedded-cpython","python_version":"3.14","capabilities":["backup.plan"]}""",
        )
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))

        val readiness = backend.checkReadiness()

        assertTrue(readiness is BackendReadiness.ProbeFailed)
    }

    @Test
    fun submitPublishesStrictBridgeRequestAndResult() = runTest {
        val gateway = FakeGateway()
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-embedded-test").toFile()
        val requestDir = root.resolve("req-1")
        val files = BridgeRequestFiles(
            requestId = "req-1",
            requestFilePath = requestDir.resolve("request.json").path,
            resultFilePath = requestDir.resolve("result.json").path,
            progressFilePath = requestDir.resolve("progress.jsonl").path,
            cancelFilePath = requestDir.resolve("cancel.json").path,
        )

        val submission = backend.submit(
            request = BridgeRequestEnvelope(requestId = "req-1", operation = "backup.plan"),
            files = files,
        )

        assertTrue(submission.accepted)
        assertTrue(requestDir.resolve("request.json").isFile)
        assertTrue(requestDir.resolve("result.json").isFile)
        assertTrue(gateway.lastRequestJson.orEmpty().contains("\"operation\":\"backup.plan\""))
        assertEquals("req-1", backend.readFinalResult(requestDir.resolve("result.json").readText()).requestId)
    }

    @Test
    fun malformedRuntimeResultFailsClosedBeforePublication() = runTest {
        val gateway = FakeGateway(resultJson = "not-json")
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-embedded-test").toFile()
        val files = BridgeRequestFiles(
            requestId = "req-2",
            requestFilePath = root.resolve("request.json").path,
            resultFilePath = root.resolve("result.json").path,
            progressFilePath = root.resolve("progress.jsonl").path,
            cancelFilePath = root.resolve("cancel.json").path,
        )

        val submission = backend.submit(
            request = BridgeRequestEnvelope(requestId = "req-2", operation = "backup.plan"),
            files = files,
        )

        assertFalse(submission.accepted)
        assertTrue(submission.readiness is BackendReadiness.ProbeFailed)
        assertFalse(root.resolve("result.json").exists())
    }


    @Test
    fun submitPublishesRequestBeforeRejectingMalformedResult() = runTest {
        val gateway = FakeGateway(resultJson = "not-json")
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-embedded-test").toFile()
        val files = BridgeRequestFiles(
            requestId = "req-durable",
            requestFilePath = root.resolve("req-durable/request.json").path,
            resultFilePath = root.resolve("req-durable/result.json").path,
            progressFilePath = root.resolve("req-durable/progress.jsonl").path,
            cancelFilePath = root.resolve("req-durable/cancel.json").path,
        )

        val submission = backend.submit(
            request = BridgeRequestEnvelope(requestId = "req-durable", operation = "backup.plan"),
            files = files,
        )

        assertFalse(submission.accepted)
        assertTrue(root.resolve("req-durable/request.json").isFile)
        assertFalse(root.resolve("req-durable/result.json").exists())
    }

    @Test
    fun progressAndCancelArePinnedToTheRequestedRoute() = runTest {
        val gateway = FakeGateway(
            progressJson = """{"protocol_version":1,"request_id":"other","seq":1,"phase":"running","message":"wrong route"}""",
            cancelJson = """{"protocol_version":1,"request_id":"other","status":"success","summary":"wrong","errors":[],"artifacts":[]}""",
        )
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-embedded-test").toFile()

        assertEquals(null, backend.progress("req-pinned"))
        val submission = backend.cancel("req-pinned", root.resolve("cancel.json").path)

        assertFalse(submission.accepted)
    }

    @Test
    fun cancelUsesEmbeddedGatewayAndPublishesNoShellCommand() = runTest {
        val gateway = FakeGateway()
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-embedded-test").toFile()
        val cancelFile = root.resolve("cancel.json")

        val submission = backend.cancel("req-cancel", cancelFile.path)

        assertTrue(submission.accepted)
        assertEquals("req-cancel", gateway.cancelledRequestId)
        assertTrue(cancelFile.readText().contains("\"action\":\"cancel\""))
    }

    @Test
    fun cancellationBeforeGatewayRegistrationSuppressesDispatchWithoutTouchingOtherWork() = runTest {
        val gateway = FakeGateway()
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-listing-cancel").toFile()
        val files = BridgeRequestFiles("listing-cancel", root.resolve("request.json").path,
            root.resolve("result.json").path, root.resolve("progress.jsonl").path, root.resolve("cancel.json").path)
        assertTrue(backend.cancelListing("listing-cancel", files.cancelFilePath).accepted)
        val submission = backend.submitCancellableListing(BridgeRequestEnvelope(requestId = "listing-cancel", operation = "filesystem.list"), files) { true }
        assertTrue(submission.accepted)
        assertEquals(null, gateway.cancelledRequestId)
        assertEquals(null, gateway.lastRequestJson)
        assertEquals(com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus.Cancelled, backend.readFinalResult(root.resolve("result.json").readText()).status)
    }

    @Test
    fun supersessionDuringReadinessNeverDispatchesListing() = runTest {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        val actual = FakeGateway()
        val gateway = object : EmbeddedRuntimeGateway by actual {
            override suspend fun readinessJson(): String { started.complete(Unit); resume.await(); return actual.readinessJson() }
        }
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-readiness-cancel").toFile()
        val files = BridgeRequestFiles("listing-wait", root.resolve("request.json").path,
            root.resolve("result.json").path, root.resolve("progress.jsonl").path, root.resolve("cancel.json").path)
        var superseded = false
        val pending = async { backend.submitCancellableListing(BridgeRequestEnvelope(requestId = "listing-wait", operation = "filesystem.list"), files) { superseded } }
        started.await()
        superseded = true
        assertTrue(backend.cancelListing("listing-wait", files.cancelFilePath).accepted)
        resume.complete(Unit)
        assertTrue(pending.await().accepted)
        assertEquals(null, actual.cancelledRequestId)
        assertEquals(null, actual.lastRequestJson)
        assertEquals(com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus.Cancelled, backend.readFinalResult(root.resolve("result.json").readText()).status)
    }

    @Test
    fun gatewayCoroutineCancellationPropagatesWithoutPublishingFailureOrAcknowledgement() = runTest {
        val actual = FakeGateway()
        val gateway = object : EmbeddedRuntimeGateway by actual {
            override suspend fun executeJson(requestJson: String): String = throw CancellationException("execute stopped")
            // Interface delegation forwards default methods to actual, not to the
            // overriding executeJson above. Inject cancellation at both entrypoints.
            override suspend fun executeCancellableJson(requestJson: String, superseded: () -> Boolean): String =
                throw CancellationException("cancellable execute stopped")
            override suspend fun progressJson(requestId: String): String = throw CancellationException("progress stopped")
            override suspend fun cancelJson(requestId: String): String = throw CancellationException("cancel stopped")
        }
        val backend = EmbeddedBkxBackend(gateway, StandardTestDispatcher(testScheduler))
        val root = Files.createTempDirectory("bkx-backend-coroutine-cancel").toFile()
        val files = BridgeRequestFiles("listing-cancelled", root.resolve("request.json").path,
            root.resolve("result.json").path, root.resolve("progress.jsonl").path, root.resolve("cancel.json").path)
        suspend fun expectCancellation(message: String, block: suspend () -> Unit) {
            try {
                block()
                throw AssertionError("Expected coroutine cancellation to propagate: $message")
            } catch (exc: CancellationException) { assertEquals(message, exc.message) }
        }
        try {
            expectCancellation("cancellable execute stopped") {
                backend.submitCancellableListing(BridgeRequestEnvelope(requestId = files.requestId,
                    operation = "filesystem.list"), files) { false }
            }
            assertTrue(root.resolve("request.json").isFile)
            assertFalse(root.resolve("result.json").exists())
            assertEquals(null, actual.lastRequestJson)
            // Dispatch registration must have been released by finally. No cancellation
            // for this completed attempt should be sent to the shared gateway.
            assertTrue(backend.cancelListing(files.requestId, files.cancelFilePath).accepted)
            assertTrue(root.resolve("cancel.json").delete())
            assertEquals(null, actual.cancelledRequestId)
            expectCancellation("execute stopped") {
                backend.submit(BridgeRequestEnvelope(requestId = files.requestId,
                    operation = "filesystem.list"), files)
            }
            assertFalse(root.resolve("result.json").exists())
            expectCancellation("progress stopped") { backend.progress(files.requestId) }
            expectCancellation("cancel stopped") { backend.cancel(files.requestId, files.cancelFilePath) }
            assertFalse(root.resolve("cancel.json").exists())
            val readinessBackend = EmbeddedBkxBackend(object : EmbeddedRuntimeGateway by actual {
                override suspend fun readinessJson(): String = throw CancellationException("readiness stopped")
            }, StandardTestDispatcher(testScheduler))
            expectCancellation("readiness stopped") { readinessBackend.checkReadiness() }
            expectCancellation("readiness stopped") {
                readinessBackend.submit(BridgeRequestEnvelope(requestId = files.requestId,
                    operation = "filesystem.list"), files)
            }
            assertFalse(root.resolve("result.json").exists())
        } finally { root.deleteRecursively() }
    }

    private class FakeGateway(
        private val resultJson: String = """{"protocol_version":1,"request_id":"req-1","status":"success","summary":"embedded ok","errors":[],"artifacts":[]}""",
        private val readinessDocument: String = """{"protocol_version":1,"backend_version":"0.0.1","runtime":"go-native-android","python_version":"none","capabilities":["backup.plan"]}""",
        private val progressJson: String = "null",
        private val cancelJson: String? = null,
    ) : EmbeddedRuntimeGateway {
        var lastRequestJson: String? = null
        var cancelledRequestId: String? = null

        override suspend fun readinessJson(): String = readinessDocument

        override suspend fun executeJson(requestJson: String): String {
            lastRequestJson = requestJson
            val requestId = Regex("\\\"request_id\\\":\\\"([^\\\"]+)\\\"").find(requestJson)?.groupValues?.get(1) ?: "req-1"
            return if (resultJson.contains("\"request_id\":\"req-1\"")) {
                resultJson.replace("\"request_id\":\"req-1\"", "\"request_id\":\"$requestId\"")
            } else {
                resultJson
            }
        }

        override suspend fun progressJson(requestId: String): String = progressJson

        override suspend fun cancelJson(requestId: String): String {
            cancelledRequestId = requestId
            return cancelJson ?: """{"protocol_version":1,"request_id":"$requestId","status":"success","summary":"cancel recorded","errors":[],"artifacts":[]}"""
        }
    }
}
