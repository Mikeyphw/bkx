package com.mikeyphw.bkx.android.feature.home

/** Presentation only: storage eligibility is always supplied by the existing picker policy. */
internal enum class StoragePickerViewport {
    Browse, Locations, Expanded;

    val showsBrowser: Boolean get() = this != Locations
    val showsLocations: Boolean get() = this != Browse

    fun showsFolderAction(allowFolderSelection: Boolean): Boolean = showsBrowser && allowFolderSelection

    fun showsConfirmationPath(allowFolderSelection: Boolean, heightDp: Float): Boolean =
        showsFolderAction(allowFolderSelection) && heightDp >= 220f

    companion object {
        // Use the safe, measured content area, not orientation or physical display pixels.
        fun resolve(widthDp: Float, heightDp: Float, locationsRequested: Boolean): StoragePickerViewport = when {
            widthDp >= 840f && heightDp >= 360f -> Expanded
            locationsRequested -> Locations
            else -> Browse
        }
    }
}
