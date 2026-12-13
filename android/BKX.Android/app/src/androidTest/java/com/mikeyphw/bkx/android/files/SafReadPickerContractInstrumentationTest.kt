package com.mikeyphw.bkx.android.files

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafReadPickerContractInstrumentationTest {
    @Test fun readOnlyDocumentAndTreeIntents() {
        val multiple = SafIntentFactory.openDocument(multiple = true)
        val single = SafIntentFactory.openDocument()
        val tree = SafIntentFactory.openTree()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, multiple.action)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, tree.action)
        assertTrue(multiple.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        assertFalse(single.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        for (intent in listOf(multiple, single, tree)) {
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertTrue(intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
            assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        }
        assertTrue(tree.flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION != 0)
    }
    @Test fun writableDestinationTreeRequestsOnlyRequiredGrants() {
        val intent = SafIntentFactory.openTree(write = true)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, intent.action)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        assertEquals(flags, intent.flags and flags)
    }
}
