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

    @JvmStatic fun main(args: Array<String>) {
        compactAndExpandedBoundaries()
        compactNeverConfirmsHiddenFolder()
        confirmationPathRespectsMeasuredHeightAndSelectionMode()
        println("STGUI01 viewport and action-visibility behavior: PASS (3 groups)")
    }
}
