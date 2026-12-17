package com.mikeyphw.bkx.android.embedded

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.core.backup.BackupCompression
import com.mikeyphw.bkx.android.core.backup.BackupDestinationSelection
import com.mikeyphw.bkx.android.core.backup.BackupPlanDraft
import com.mikeyphw.bkx.android.core.backup.BackupPlanPreview
import com.mikeyphw.bkx.android.core.backup.BackupRequestBuilder
import com.mikeyphw.bkx.android.core.backup.BackupSourceSelection
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit physical/emulator acceptance using isolated app-owned shared media.
 * No access to the operator's Documents folder and no production data changes. */
@RunWith(AndroidJUnit4::class)
class BackupPublicationDeviceTest {
    @Test
    fun gzipAndZstdCreateVerifiedArchivesOnSharedStorage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parent = requireNotNull(context.externalMediaDirs.firstOrNull { it != null }) {
            "No app-owned external media directory is available"
        }
        val id = UUID.randomUUID().toString()
        val root = File(parent, "bkx-iq21-hf04-$id")
        val source = File(root, "source")
        val destination = File(root, "destination")
        val gateway = GoNativeGateway(context)
        try {
            assertTrue("Could not create shared-storage fixture", source.mkdirs() && destination.mkdirs())
            File(source, "fixture.txt").writeText("BKX shared storage qualification\n".repeat(100))
            val builder = BackupRequestBuilder()
            for (compression in listOf(BackupCompression.Gzip, BackupCompression.Zstd)) {
                val name = "hf04-${compression.protocolValue}"
                val draft = BackupPlanDraft(
                    source = BackupSourceSelection("source", "Source", source.absolutePath),
                    destination = BackupDestinationSelection("destination", "Destination", destination.absolutePath),
                    archiveName = name,
                    compression = compression,
                )
                val plan = builder.buildPlanRequest("$name-plan-$id", draft)
                val reviewed = BridgeJson.parseFinalResult(gateway.executeJson(BridgeJson.encodeRequest(plan)), plan.requestId)
                assertEquals(reviewed.summary, BridgeResultStatus.Success, reviewed.status)
                val token = requireNotNull(reviewed.artifacts.single { it.label == "backup_plan" }.sha256)
                val preview = BackupPlanPreview(plan.requestId, token, draft.fingerprint())
                val create = builder.buildCreateRequest("$name-create-$id", draft, preview)
                val result = BridgeJson.parseFinalResult(gateway.executeJson(BridgeJson.encodeRequest(create)), create.requestId)
                assertEquals(result.summary, BridgeResultStatus.Success, result.status)
                val archive = result.artifacts.single { it.label == "backup_archive" }
                val path = File(archive.path)
                assertEquals(destination.canonicalFile, path.canonicalFile.parentFile)
                assertTrue("Archive does not exist: ${archive.path}", path.isFile && path.length() > 0)
                val digest = MessageDigest.getInstance("SHA-256").digest(path.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
                assertEquals("Readback digest mismatch", archive.sha256, digest)
                assertTrue("Committed publication marker remains", !File(path.absolutePath + ".bkx-publish.json").exists())
            }
        } finally {
            gateway.close()
            root.deleteRecursively() // only the uniquely named, test-owned fixture
        }
    }
}
