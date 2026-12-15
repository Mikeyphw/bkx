package com.mikeyphw.bkx.android.core.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeBulkSelectionTest {
    private fun bulk(selected: List<String>, visible: List<String>, capacity: Int = 8, invert: Boolean = false) =
        NativeSelectionBasket.bulk(selected, visible, capacity, invert) { it }

    @Test fun selectVisiblePreservesOtherFoldersAndOrder() {
        assertEquals(listOf("/a/x", "/b/y", "/b/z"), bulk(listOf("/a/x", "/b/y"), listOf("/b/y", "/b/z")))
    }
    @Test fun invertOnlyChangesVisibleScope() {
        assertEquals(listOf("/a/x", "/b/z"), bulk(listOf("/a/x", "/b/y"), listOf("/b/y", "/b/z"), invert = true))
    }
    @Test fun capacityFailureIsAtomic() {
        val previous = listOf("/a/x")
        assertTrue(runCatching { bulk(previous, listOf("/b/y", "/b/z"), 2) }.isFailure)
        assertEquals(listOf("/a/x"), previous)
    }
    @Test fun aliasDuplicatesAndAncestorOverlapAreRejected() {
        assertTrue(NativeSelectionBasket.overlaps("/sdcard/DCIM", "/storage/emulated/0/DCIM/x"))
        assertFalse(NativeSelectionBasket.overlaps("/a/b", "/a/b2"))
        assertTrue(runCatching { bulk(listOf("/sdcard/DCIM/x"), listOf("/storage/emulated/0/DCIM")) }.isFailure)
        assertEquals(listOf("/sdcard/x"), bulk(emptyList(), listOf("/sdcard/x", "/storage/emulated/0/x")))
    }
    @Test fun inversionCanRemoveDescendantBeforeAddingFolder() {
        assertEquals(listOf("/a"), bulk(listOf("/a/x"), listOf("/a/x", "/a"), invert = true))
    }
    @Test fun folderObservationDoesNotPretendToKnowRecursiveSize() {
        assertTrue(NativeSelectionBasket.matchesEntryObservation("/a", 4096, 100, true, "/a", true, 8192, 100))
        assertFalse(NativeSelectionBasket.matchesEntryObservation("/a", 4096, 100, true, "/a", false, 4096, 100))
        assertFalse(NativeSelectionBasket.matchesEntryObservation("/a", 4096, 100, true, "/a", true, 4096, 101))
        assertFalse(NativeSelectionBasket.matchesEntryObservation("/a", 4096, 100, false, "/a", false, 8192, 100))
    }
}
