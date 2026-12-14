package com.mikeyphw.bkx.android.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.core.files.VolumeBackupTrigger
import com.mikeyphw.bkx.android.storage.AndroidStorageAccessManager
import com.mikeyphw.bkx.android.storage.AndroidVolumeAttachment
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in, read-only live public-volume check on an independently selected
 * physical test device. No automatic mounting, permissions, writes or root. */
@RunWith(AndroidJUnit4::class)
class StorageDeviceObservationInstrumentationTest {
    @Test fun selectedPublicVolumeMatchesPlatformAttachment() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit STG16 live volume qualification required", args.getString("bkxStg16") == "true")
        val uuid = requireNotNull(args.getString("bkxStg16VolumeUuid"))
        require(uuid.matches(Regex("[a-z0-9][a-z0-9_-]{0,127}")))
        val expectWrite = when (args.getString("bkxStg16Writable")) {
            "true" -> true
            "false" -> false
            else -> error("Explicit expected write capability required")
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val access = AndroidStorageAccessManager(context)
        val first = access.discoverEndpointCapabilities(rootAvailable = false)
        val selected = requireNotNull(VolumeBackupTrigger.exactVolume(uuid, first, write = false)) {
            "Selected public volume unavailable or ambiguous"
        }
        val observer = AndroidVolumeAttachment(context)
        val read = observer.observe(uuid, first, write = false)
        assertNotNull("Live read attachment required", read)
        assertTrue("Unexpected observed attachment", read?.root == selected.mountPath)
        val fresh = access.discoverEndpointCapabilities(rootAvailable = false)
        assertTrue("Live attachment changed during read-only observation", observer.observe(uuid, fresh, write = false) == read)
        val writable = observer.observe(uuid, fresh, write = true)
        if (expectWrite) assertTrue("Live write attachment required", writable == read) else assertNull("Expected write refusal", writable)
        assertNull("A catalog without the selected mount must not authorize it", observer.observe(uuid, emptyList(), write = false))
        assertTrue("Live mount must not be reported absent", !observer.absent(uuid, selected.mountPath))
    }
}
