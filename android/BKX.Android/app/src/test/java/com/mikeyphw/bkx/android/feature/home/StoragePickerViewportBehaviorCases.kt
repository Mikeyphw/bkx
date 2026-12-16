package com.mikeyphw.bkx.android.feature.home

internal object StoragePickerViewportBehaviorCases {
    fun compactAndExpandedBoundaries() {
        check(StoragePickerViewport.resolve(320f, 640f, false) == StoragePickerViewport.Browse)
        check(StoragePickerViewport.resolve(320f, 640f, true) == StoragePickerViewport.Locations)
        check(StoragePickerViewport.resolve(839f, 360f, false) == StoragePickerViewport.Browse)
        check(StoragePickerViewport.resolve(840f, 359f, true) == StoragePickerViewport.Locations)
        check(StoragePickerViewport.resolve(840f, 360f, false) == StoragePickerViewport.Expanded)
        check(StoragePickerViewport.resolve(1200f, 700f, true) == StoragePickerViewport.Expanded)
        check(StoragePickerViewport.resolve(1000f, 180f, false) == StoragePickerViewport.Browse)
        check(StoragePickerViewport.resolve(1000f, 180f, true) == StoragePickerViewport.Locations)
    }

    fun compactNeverConfirmsHiddenFolder() {
        val browse = StoragePickerViewport.Browse
        val locations = StoragePickerViewport.Locations
        val expanded = StoragePickerViewport.Expanded
        check(browse.showsBrowser && !browse.showsLocations)
        check(!locations.showsBrowser && locations.showsLocations)
        check(expanded.showsBrowser && expanded.showsLocations)
        check(browse.showsFolderAction(true) && expanded.showsFolderAction(true))
        check(!locations.showsFolderAction(true))
        check(StoragePickerViewport.values().none { it.showsFolderAction(false) })
    }

    fun confirmationPathRespectsMeasuredHeightAndSelectionMode() {
        for (viewport in StoragePickerViewport.values()) {
            check(!viewport.showsConfirmationPath(true, 219f))
            check(!viewport.showsConfirmationPath(false, 480f))
            check(viewport.showsConfirmationPath(true, 220f) == viewport.showsBrowser)
            check(viewport.showsConfirmationPath(true, 480f) == viewport.showsBrowser)
            check(viewport.showsFolderAction(true) == viewport.showsBrowser)
        }
    }

    fun largeTextAndNarrowWindowBoundaries() {
        check(StoragePickerViewport.resolve(840f, 600f, false, 1.5f) == StoragePickerViewport.Browse)
        check(StoragePickerViewport.resolve(840f, 600f, true, 1.5f) == StoragePickerViewport.Locations)
        check(StoragePickerViewport.resolve(1260f, 540f, false, 1.5f) == StoragePickerViewport.Expanded)
        check(StoragePickerViewport.resolve(839f, 360f, false, .8f) == StoragePickerViewport.Browse)
        check(StoragePickerAdaptivePolicy.stackActions(320f, 480f, 1f))
        check(StoragePickerAdaptivePolicy.stackActions(360f, 480f, 2f))
        check(!StoragePickerAdaptivePolicy.stackActions(320f, 210f, 1f))
        check(!StoragePickerAdaptivePolicy.stackActions(600f, 600f, 1f))
        check(StoragePickerAdaptivePolicy.compactNavigation(280f, 600f, 1f))
        check(StoragePickerAdaptivePolicy.compactNavigation(600f, 250f, 1.5f))
        check(!StoragePickerAdaptivePolicy.compactNavigation(360f, 250f, 1f))
        check(StoragePickerAdaptivePolicy.compactBrowseChrome(780f, 220f, 1f))
        check(StoragePickerAdaptivePolicy.compactBrowseChrome(500f, 319f, 1f))
        check(!StoragePickerAdaptivePolicy.compactBrowseChrome(500f, 320f, 1f))
        check(!StoragePickerAdaptivePolicy.compactBrowseChrome(390f, 220f, 1f))
        check(!StoragePickerAdaptivePolicy.compactBrowseChrome(320f, 480f, 1.6f))
        check(StoragePickerAdaptivePolicy.compactBrowseChrome(780f, 300f, 1.6f))
        check(!StoragePickerAdaptivePolicy.compactBrowseChrome(600f, 300f, 1.6f))
        check(!StoragePickerAdaptivePolicy.showPath(StoragePickerViewport.Browse, true, 300f, 1.5f))
        check(StoragePickerAdaptivePolicy.showPath(StoragePickerViewport.Browse, true, 330f, 1.5f))
        check(!StoragePickerAdaptivePolicy.showPath(StoragePickerViewport.Locations, true, 1000f, 1f))
        check(!StoragePickerAdaptivePolicy.showPath(StoragePickerViewport.Browse, false, 1000f, 1f))
    }

    @JvmStatic fun main(args: Array<String>) {
        compactAndExpandedBoundaries()
        compactNeverConfirmsHiddenFolder()
        confirmationPathRespectsMeasuredHeightAndSelectionMode()
        largeTextAndNarrowWindowBoundaries()
        println("STGUI01/STGUI11 viewport, action visibility and large-text behavior: PASS (4 groups)")
    }
}
