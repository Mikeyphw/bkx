package com.mikeyphw.bkx.android.files

import android.content.Intent
import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPickerContractInstrumentationTest {
    @Test fun advertisedReadRoutesNeverRequestWrite() {
        for (action in ExternalPickerAction.entries) {
            val intent = AndroidExternalPicker.request(FilesystemSelectionTarget.BackupSource, action)
            assertEquals(null, intent.component)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            assertEquals(!action.transientOnly, intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
            assertEquals(action != ExternalPickerAction.OpenTree, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        }
        val legacy = AndroidExternalPicker.request(FilesystemSelectionTarget.BackupSource, ExternalPickerAction.GetContent)
        assertEquals(Intent.ACTION_GET_CONTENT, legacy.action)
        assertEquals("*/*", legacy.type)
        assertTrue(legacy.hasCategory(Intent.CATEGORY_OPENABLE))
    }

    @Test fun destinationRequiresTreeAndTransientResultCannotAcquireNewGrant() {
        val target = FilesystemSelectionTarget.BackupArchiveDestination
        val tree = AndroidExternalPicker.request(target, ExternalPickerAction.OpenTree)
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val persist = Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, tree.action)
        assertEquals(rw or persist, tree.flags and (rw or persist))
        for (action in listOf(ExternalPickerAction.OpenDocument, ExternalPickerAction.GetContent)) {
            assertTrue(runCatching { AndroidExternalPicker.request(target, action) }.isFailure)
        }
        assertEquals(rw, AndroidExternalPicker.resultFlags(ExternalPickerAction.GetContent, rw or persist))
        assertEquals(rw or persist, AndroidExternalPicker.resultFlags(ExternalPickerAction.OpenTree, rw or persist))
        assertEquals(0, AndroidExternalPicker.resultFlags(ExternalPickerAction.OpenDocument, 0))
    }
}
