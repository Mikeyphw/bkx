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
        fun resolve(widthDp: Float, heightDp: Float, locationsRequested: Boolean, fontScale: Float = 1f): StoragePickerViewport = when {
            widthDp >= 840f * fontScale.coerceAtLeast(1f) && heightDp >= 360f * fontScale.coerceAtLeast(1f) -> Expanded
            locationsRequested -> Locations
            else -> Browse
        }
    }
}

/** Responsive chrome budget; never scale down user text to fit. */
internal object StoragePickerAdaptivePolicy {
    fun stackActions(widthDp: Float, heightDp: Float, fontScale: Float): Boolean =
        widthDp < 360f * fontScale.coerceAtLeast(1f) && heightDp >= 360f + 100f * (fontScale.coerceAtLeast(1f) - 1f)

    // Reserve the vertical budget of a wide, short browse pane for the actual
    // directory rows. Width is measured after pane allocation and insets.
    fun compactBrowseChrome(widthDp: Float, heightDp: Float, fontScale: Float): Boolean =
        widthDp >= 440f * fontScale.coerceAtLeast(1f) && heightDp < 320f * fontScale.coerceAtLeast(1f)

    fun compactNavigation(widthDp: Float, heightDp: Float, fontScale: Float): Boolean =
        heightDp < 200f * fontScale.coerceAtLeast(1f) || widthDp < 300f * fontScale.coerceAtLeast(1f)

    fun showPath(viewport: StoragePickerViewport, folderSelection: Boolean, heightDp: Float, fontScale: Float): Boolean =
        viewport.showsConfirmationPath(folderSelection, heightDp / fontScale.coerceAtLeast(1f))
}
