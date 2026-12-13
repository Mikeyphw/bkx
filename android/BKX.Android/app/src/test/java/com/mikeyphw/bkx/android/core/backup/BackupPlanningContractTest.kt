package com.mikeyphw.bkx.android.core.backup

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPlanningContractTest {
    private val draft = BackupPlanDraft(
        source = BackupSourceSelection(
            sourceId = "src-1",
            label = "Pictures",
            stagedPath = "/shared/bkx/staging/src-1",
            originalUri = "content://media/pictures",
        ),
        destination = BackupDestinationSelection(
            destinationId = "dst-1",
            label = "Download",
            stagedDirectoryPath = "/shared/bkx/backups",
        ),
        archiveName = "Photos 2026",
        filters = BackupFilterRules(
            includePatterns = listOf("**/*.jpg"),
            excludePatterns = listOf("cache/**"),
            includeHidden = false,
            followSymlinks = false,
        ),
        compression = BackupCompression.Zstd,
        split = BackupSplitPolicy(enabled = true, chunkSizeBytes = 64L * 1024L * 1024L),
        verification = BackupVerificationPolicy(verifyAfterCreate = true),
    )

    @Test
    fun backupDraftCapturesSourceDestinationFiltersCompressionSplitAndVerify() {
        assertEquals("Pictures", draft.source?.label)
        assertEquals("Download", draft.destination?.label)
        assertEquals("Photos 2026", draft.archiveName)
        assertEquals(listOf("**/*.jpg"), draft.filters.includePatterns)
        assertEquals(listOf("cache/**"), draft.filters.excludePatterns)
        assertEquals(BackupCompression.Zstd, draft.compression)
        assertEquals(64L * 1024L * 1024L, draft.split.chunkSizeBytes)
        assertTrue(draft.verification.verifyAfterCreate)
        assertTrue(draft.validationIssues().isEmpty())
    }

    @Test
    fun backupCreateIsGeneratedOnlyFromMatchingPlanPreview() {
        val builder = BackupRequestBuilder()
        val plan = builder.buildPlanRequest("req-plan", draft)
        val preview = BackupPlanPreview(
            requestId = plan.requestId,
            planToken = "token-1",
            draftFingerprint = draft.fingerprint(),
            warnings = listOf(BackupPlanWarning("large_source", "Large backup may take a while.")),
            verificationExpectations = listOf(BackupVerificationExpectation("verify_hash", "BKX must verify SHA-256.")),
        )

        val create = builder.buildCreateRequest("req-create", draft, preview)

        assertEquals("backup.plan", plan.operation)
        assertEquals("backup.create", create.operation)
        assertEquals("req-plan", create.payload["plan_request_id"]?.jsonPrimitive?.content)
        assertEquals("token-1", create.payload["plan_token"]?.jsonPrimitive?.content)
    }

    @Test
    fun mixedSourcesUseOnlyPluralWireContractAndInvalidatePriorPreview() {
        val added = BackupSourceSelection("native", "Native document", "/storage/emulated/0/report.txt")
        val mixed = draft.addSources(listOf(added))
        val payload = BackupRequestBuilder().buildPlanRequest("req-mixed", mixed).payload
        assertFalse(payload.containsKey("source"))
        assertEquals(mixed.filesystemSources, payload.getValue("sources").jsonArray.map { it.jsonObject.getValue("staged_path").jsonPrimitive.content })
        assertTrue(BackupRequestBuilder().buildPlanRequest("req-single", draft).payload.containsKey("source"))
        assertFalse(BackupRequestBuilder().buildPlanRequest("req-single", draft).payload.containsKey("sources"))
        val preview = BackupPlanPreview("req-single", "token", draft.fingerprint())
        assertTrue(runCatching { BackupRequestBuilder().buildCreateRequest("req-create", mixed, preview) }.isFailure)
    }

    @Test fun safOutputIsBoundToStageAndAlwaysVerified() {
        val uri = "content://documents/tree/USB%3A"
        val grant = com.mikeyphw.bkx.android.core.files.PersistedUriGrantRecord(uri, com.mikeyphw.bkx.android.core.files.UserSelectionKind.Tree, true, true, com.mikeyphw.bkx.android.core.files.UriGrantState.Active, 1L)
        val id = "export-" + "a".repeat(32)
        val stage = "/private/$id"
        val selected = com.mikeyphw.bkx.android.core.files.ProviderDestinationSelection(uri, "USB", grant, id, stage)
        val saf = draft.copy(destination = BackupDestinationSelection(id, "USB", stage, selected), split = BackupSplitPolicy(), verification = BackupVerificationPolicy(verifyAfterCreate = false))
        val payload = BackupRequestBuilder().buildPlanRequest("req-saf", saf).payload
        assertTrue(payload.getValue("saf_stage_only").jsonPrimitive.boolean)
        assertEquals(stage, payload.getValue("destination").jsonObject.getValue("staged_directory_path").jsonPrimitive.content)
        assertTrue(payload.getValue("archive").jsonObject.getValue("verification").jsonObject.getValue("verify_after_create").jsonPrimitive.boolean)
        assertFalse(payload.toString().contains(uri))
        assertTrue(saf.copy(split = draft.split).validationIssues().contains(BackupPlanIssue.ProviderDestinationSplitUnsupported))
        assertFalse(BackupRequestBuilder().buildPlanRequest("req-native", draft).payload.containsKey("saf_stage_only"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDraftCannotPlan() {
        BackupRequestBuilder().buildPlanRequest("req-plan", BackupPlanDraft())
    }

    @Test(expected = IllegalArgumentException::class)
    fun unpreviewedDraftCannotCreate() {
        BackupRequestBuilder().buildCreateRequest("req-create", draft, preview = null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun stalePreviewCannotCreate() {
        BackupRequestBuilder().buildCreateRequest(
            requestId = "req-create",
            draft = draft.copy(compression = BackupCompression.Gzip),
            preview = BackupPlanPreview(
                requestId = "req-plan",
                planToken = "token-1",
                draftFingerprint = draft.fingerprint(),
            ),
        )
    }


    @Test
    fun customArchiveNameNormalizesBakeryExtensionCaseInsensitively() {
        assertEquals("Phone photos", draft.copy(archiveName = " Phone photos.BAKERY ").normalizedArchiveName())
        assertTrue(draft.copy(archiveName = ".bakery").validationIssues().contains(BackupPlanIssue.InvalidArchiveName))
    }

    @Test
    fun invalidCustomArchiveNameBlocksPlanning() {
        val invalid = draft.copy(archiveName = "folder/name")
        assertTrue(invalid.validationIssues().contains(BackupPlanIssue.InvalidArchiveName))
        assertFalse(BackupPlanningUiState(draft = invalid, validationIssues = invalid.validationIssues()).canRequestPlan)
    }

    @Test
    fun planningStateRendersWarningsAndVerificationExpectationsBeforeExecution() {
        val preview = BackupPlanPreview(
            requestId = "req-plan",
            planToken = "token-1",
            draftFingerprint = draft.fingerprint(),
            warnings = listOf(BackupPlanWarning("filter_overlap", "An exclude rule overlaps an include rule.")),
            verificationExpectations = listOf(BackupVerificationExpectation("verify_manifest", "Manifest must be verified before success.")),
        )
        val state = BackupPlanningUiState.withPreview(draft, preview)

        assertTrue(state.canRequestPlan)
        assertTrue(state.canCreateBackup)
        assertEquals("filter_overlap", state.preview?.warnings?.single()?.code)
        assertEquals("verify_manifest", state.preview?.verificationExpectations?.single()?.code)
    }

    @Test
    fun uiToRequestPayloadMatchesEquivalentCliBackupIntent() {
        val intent = BackupCliIntent(
            sourcePath = "/home/user/photos",
            destinationPath = "/sdcard/Download/bkx",
            archiveName = "Phone photos.bakery",
            includePatterns = listOf("**/*.jpg"),
            excludePatterns = listOf("cache/**"),
            includeHidden = false,
            compression = BackupCompression.Zstd,
            splitChunkSizeBytes = 32L * 1024L * 1024L,
            verifyAfterCreate = true,
        )
        val request = BackupRequestBuilder().buildPlanRequest(
            requestId = "req-cli-parity",
            draft = BackupPlanDraft.fromCliIntent(intent),
        )

        assertEquals("backup.plan", request.operation)
        assertEquals("/home/user/photos", request.payload["source"]?.jsonObject?.get("staged_path")?.jsonPrimitive?.content)
        assertEquals("/sdcard/Download/bkx", request.payload["destination"]?.jsonObject?.get("staged_directory_path")?.jsonPrimitive?.content)
        assertEquals("Phone photos", request.payload["archive"]?.jsonObject?.get("archive_name")?.jsonPrimitive?.content)
        assertEquals("zstd", request.payload["archive"]?.jsonObject?.get("compression")?.jsonPrimitive?.content)
        assertEquals("archive.compression.zstd", BackupCompression.Zstd.requiredCapability)
        assertTrue(request.payload["archive"]?.jsonObject?.get("verification")?.jsonObject?.get("verify_after_create")?.jsonPrimitive?.boolean == true)
        assertFalse(request.payload.toString().contains("backup.create"))
    }
}
