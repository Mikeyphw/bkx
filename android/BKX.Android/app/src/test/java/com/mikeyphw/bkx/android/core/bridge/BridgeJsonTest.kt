package com.mikeyphw.bkx.android.core.bridge

import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeJsonTest {
    @Test
    fun parsesExactlyOneFinalResultDocument() {
        val result = BridgeJson.parseFinalResult(
            """
            {"protocol_version":1,"request_id":"abc","status":"success","summary":"done"}
            """.trimIndent(),
        )

        assertEquals("abc", result.requestId)
        assertEquals(BridgeResultStatus.Success, result.status)
    }

    @Test(expected = BridgeProtocolException::class)
    fun rejectsMultipleFinalResultDocuments() {
        BridgeJson.parseFinalResult(
            """
            {"protocol_version":1,"request_id":"abc","status":"success"}
            {"protocol_version":1,"request_id":"abc","status":"failure"}
            """.trimIndent(),
        )
    }

    @Test(expected = BridgeProtocolException::class)
    fun rejectsUnsupportedProtocolVersion() {
        BridgeJson.parseFinalResult(
            """
            {"protocol_version":2,"request_id":"abc","status":"success"}
            """.trimIndent(),
        )
    }

    @Test(expected = BridgeProtocolException::class)
    fun rejectsMalformedResultJson() {
        BridgeJson.parseFinalResult("not-json")
    }


    @Test(expected = BridgeProtocolException::class)
    fun rejectsPartialFinalResultJson() {
        BridgeJson.parseFinalResult("{\"protocol_version\":1,\"request_id\":\"abc\",\"status\":\"success\"")
    }

    @Test(expected = BridgeProtocolException::class)
    fun rejectsFinalResultForWrongRequestId() {
        BridgeJson.parseFinalResult(
            """{"protocol_version":1,"request_id":"other","status":"success","summary":"done"}""",
            expectedRequestId = "expected",
        )
    }

    @Test(expected = BridgeProtocolException::class)
    fun rejectsProgressForWrongRequestId() {
        BridgeJson.parseProgress(
            """{"protocol_version":1,"request_id":"other","seq":1,"phase":"running","message":"wrong"}""",
            expectedRequestId = "expected",
        )
    }

    @Test
    fun encodesVersionedRequestAndCancelDocuments() {
        val request = BridgeRequestEnvelope(requestId = "req-1", operation = "backend.capabilities")
        val requestJson = BridgeJson.encodeRequest(request)
        val cancelJson = BridgeJson.encodeCancel(BridgeCancelEnvelope(requestId = "req-1"))

        assertEquals(request, BridgeJson.json.decodeFromString<BridgeRequestEnvelope>(requestJson))
        assertEquals("cancel", BridgeJson.json.decodeFromString<BridgeCancelEnvelope>(cancelJson).action)
    }

    @Test
    fun structuredDirectoryPageDecodesWithoutSummaryParsing() {
        val result = BridgeJson.parseFinalResult(
            """{"protocol_version":1,"request_id":"list-1","status":"success","summary":"arbitrary display text","directory_page":{"version":1,"requested_path":"/sdcard/link","resolved_path":"/storage/emulated/0/a. More entries are available","route":"native","snapshot_id":"snap","mount_identity":"","show_hidden":true,"requested_limit":500,"effective_limit":500,"offset":0,"returned":0,"total":0,"has_more":false}}""",
            expectedRequestId = "list-1",
        )
        val page = requireNotNull(result.directoryPage)
        assertEquals("/storage/emulated/0/a. More entries are available", page.resolvedPath)
        assertEquals(false, page.hasMore)
        assertEquals(0, page.total)
        assertEquals(null, BridgeJson.parseFinalResult("""{"protocol_version":1,"request_id":"legacy","status":"success"}""").directoryPage)
    }

    @Test(expected = BridgeProtocolException::class)
    fun malformedStructuredMetadataCannotFallBackToLegacySummary() {
        BridgeJson.parseFinalResult("""{"protocol_version":1,"request_id":"list-1","status":"success","summary":"Listed 0 of 0 remote entries.","directory_page":{"version":1,"total":0}}""")
    }
    @Test
    fun adaptiveDirectoryMetadataKeepsProjectionAndShortPage() {
        val result = BridgeJson.parseFinalResult(
            """{"protocol_version":1,"request_id":"list-v2","status":"success","summary":"display","directory_page":{"version":2,"requested_path":"/sdcard","resolved_path":"/storage/emulated/0","route":"native","snapshot_id":"snap","mount_identity":"","show_hidden":true,"requested_limit":500,"effective_limit":500,"offset":73,"returned":17,"total":1000,"has_more":true,"projection":"{\"kind\":\"All\",\"sort\":\"Name\"}"}}""", expectedRequestId = "list-v2")
        val page = requireNotNull(result.directoryPage)
        assertEquals(2, page.version)
        assertEquals(17, page.returned)
        assertEquals("{\"kind\":\"All\",\"sort\":\"Name\"}", page.projection)
    }
}
