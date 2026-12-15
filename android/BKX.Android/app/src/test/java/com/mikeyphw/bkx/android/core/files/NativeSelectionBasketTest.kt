package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class NativeSelectionBasketTest {
    @Test fun acrossDirectoriesRetainsOrderAndToggles() {
        val a = "/storage/emulated/0/Download/a"
        val b = "/storage/emulated/0/Documents/b"
        var basket = NativeSelectionBasket.toggle(emptyList(), a, 2) { it }
        basket = NativeSelectionBasket.toggle(basket, b, 2) { it }
        check(basket == listOf(a, b))
        check(NativeSelectionBasket.toggle(basket, "/sdcard/Download/a", 2) { it } == listOf(b))
    }
    @Test fun capAndRemoval() {
        val old = listOf("/a", "/b")
        check(NativeSelectionBasket.toggle(old, "/c", 2) { it } == old)
        check(NativeSelectionBasket.toggle(old, "/a", 0) { it } == listOf("/b"))
        check(NativeSelectionBasket.remove(old, "/a") { it } == listOf("/b"))
    }
    @Test fun aliasIdentityIsSegmentBoundAndCaseSensitive() {
        check(NativeSelectionBasket.identity("/storage/self/primary/a") == "/storage/emulated/0/a")
        check(NativeSelectionBasket.identity("/sdcardx/a") == "/sdcardx/a")
        check(NativeSelectionBasket.identity("/sdcard/A") != NativeSelectionBasket.identity("/sdcard/a"))
    }
    @Test fun rejectsChangedMissingOrWrongKindObservations() {
        fun match(path: String = "/a", file: Boolean = true, size: Long? = 3, modified: Long? = 4) =
            NativeSelectionBasket.matchesObservation("/a", 3, 4, path, file, size, modified)
        check(match()); check(!match(path = "/b")); check(!match(file = false)); check(!match(size = 5)); check(!match(modified = 6)); check(!match(size = null)); check(!match(modified = null))
    }
    @Test fun nullCapturedMetadataStillRequiresFreshObservation() {
        check(NativeSelectionBasket.matchesObservation("/a", null, null, "/a", true, 0, 0))
        check(!NativeSelectionBasket.matchesObservation("/a", null, null, "/a", true, null, 0))
    }
}
