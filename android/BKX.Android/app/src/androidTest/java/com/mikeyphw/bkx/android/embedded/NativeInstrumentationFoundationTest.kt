package com.mikeyphw.bkx.android.embedded

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.BuildConfig
import com.mikeyphw.bkx.android.core.bridge.BridgeJson
import com.mikeyphw.bkx.android.core.bridge.BridgeRequestEnvelope
import com.mikeyphw.bkx.android.core.bridge.BridgeResultStatus
import com.mikeyphw.bkx.android.core.files.DirectoryProjectionCriteria
import com.mikeyphw.bkx.android.core.settings.RootAccessMode
import com.mikeyphw.bkx.android.root.RootBkxServiceClient
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Identical functional expectations on native Android ARM64 and hosted AMD64.
 * No assume/skip for missing executable, ABI mismatch or unexpected edition. */
@RunWith(AndroidJUnit4::class)
class NativeInstrumentationFoundationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun checkExecutable(file: File) {
        assertTrue("Missing extracted executable: ${file.name}", file.isFile && file.canExecute())
        val header = ByteArray(20)
        DataInputStream(file.inputStream()).use { it.readFully(header) }
        assertTrue(header.copyOfRange(0, 6).contentEquals(byteArrayOf(0x7f, 69, 76, 70, 2, 1)))
        val machine = (header[18].toInt() and 255) or ((header[19].toInt() and 255) shl 8)
        assertEquals(if (GoNativeGateway.ABI == "x86_64") 62 else 183, machine)
        // Match the extracted, actually executable bytes to the installed base APK.
        // No platform-specific hash expectation or alternate test runtime.
        fun digest(stream: java.io.InputStream): ByteArray = stream.use {
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                md.update(buffer, 0, count)
            }
            md.digest()
        }
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            val entry = requireNotNull(apk.getEntry("lib/${GoNativeGateway.ABI}/${file.name}"))
            assertTrue("Extracted executable differs from installed APK: ${file.name}",
                digest(file.inputStream()).contentEquals(digest(apk.getInputStream(entry))))
        }
    }

    @Test fun nativeAbiAndEditionContract() = runBlocking {
        withContext(Dispatchers.IO) {
            assertTrue(Build.SUPPORTED_ABIS.contains(GoNativeGateway.ABI))
            assertEquals(BuildConfig.BKX_RUNTIME_ABI, GoNativeGateway.ABI)
            val native = File(context.applicationInfo.nativeLibraryDir)
            checkExecutable(native.resolve("libbkxgo.so"))
            val rclone = native.resolve("libbkxrclone_exec.so")
            if (BuildConfig.FLAVOR == "embedded") {
                checkExecutable(rclone)
                val config = File.createTempFile("bkx-native-probe-", ".conf", context.cacheDir)
                try {
                    val process = ProcessBuilder(rclone.absolutePath, "version", "--config", config.absolutePath)
                        .redirectErrorStream(true).start()
                    try {
                        assertTrue("bclone version did not terminate", process.waitFor(30, TimeUnit.SECONDS))
                        val output = process.inputStream.bufferedReader().use { it.readText() }
                        assertEquals(output, 0, process.exitValue())
                        val provenance = Properties().apply {
                            context.assets.open("bkx-rclone-runtime.properties").use { load(it) }
                        }
                        assertEquals("rclone v${provenance.getProperty("version")}", output.lineSequence().first())
                        val arch = if (GoNativeGateway.ABI == "x86_64") "amd64" else "arm64"
                        assertTrue(output, Regex("os/type:\\s*android(?:\\s|$)").containsMatchIn(output))
                        assertEquals(arch, provenance.getProperty("android_arch"))
                        if (GoNativeGateway.ABI == "x86_64") {
                            assertEquals("reviewed-source-lock", provenance.getProperty("resolution"))
                            assertEquals("true", provenance.getProperty("instrumentation_only"))
                        }
                        assertTrue(output, Regex("os/arch:\\s*$arch(?:\\s|$)").containsMatchIn(output))
                    } finally { process.destroyForcibly() }
                } finally { config.delete() }
            } else {
                assertEquals("lite", BuildConfig.FLAVOR)
                assertFalse("Lite must not package bclone", rclone.exists())
            }
        }
    }

    @Test fun nativeProjectionHasArchitectureIndependentResults() = runBlocking {
        val root = context.filesDir.resolve("iq-parity-${UUID.randomUUID()}")
        val gateway = GoNativeGateway(context)
        val rootClient = RootBkxServiceClient(context)
        val route = RootAwareGateway(gateway, rootClient) { RootAccessMode.Disabled }
        try {
            assertTrue(root.mkdir())
            listOf("beta.ZIP", "Alpha.zip", "K.zip", "z.txt", "Sigma.zip").forEach {
                assertTrue(root.resolve(it).createNewFile())
            }
            assertTrue(gateway.isAvailable())
            val projection = requireNotNull(DirectoryProjectionCriteria("", "Files", "Name", false, false,
                setOf("zip"), null, null, null, null).wire())
            val id = "iq-${UUID.randomUUID()}"
            val request = BridgeRequestEnvelope(requestId = id, operation = "filesystem.list", payload = buildJsonObject {
                put("path", root.canonicalPath); put("limit", 64); put("offset", 0); put("show_hidden", true)
                put("directory_page_metadata", true); put("directory_adaptive_pages", true)
                put("directory_snapshot_id", UUID.randomUUID().toString()); put("directory_projection", projection)
            })
            val result = BridgeJson.parseFinalResult(route.executeJson(BridgeJson.encodeRequest(request)), id)
            assertEquals(result.summary, BridgeResultStatus.Success, result.status)
            assertEquals(2, result.directoryPage?.version)
            assertEquals(listOf("Alpha.zip", "beta.ZIP", "K.zip", "Sigma.zip"), result.artifacts.map { File(it.path).name })
        } finally {
            withContext(Dispatchers.Main.immediate) { rootClient.release() }
            withContext(Dispatchers.IO) { gateway.close(); root.deleteRecursively() }
        }
    }
}
