package com.mikeyphw.bkx.android.feature.home

/** Display-only adaptation. Never affects paths, source eligibility or saved layout preference. */
internal object StoragePickerAccessibilityPolicy {
    private fun scale(fontScale: Float): Float = fontScale.takeIf { it.isFinite() }?.coerceIn(1f, 3f) ?: 1f
    fun cellWidth(baseDp: Float, fontScale: Float): Float = baseDp * scale(fontScale)
    fun nameLines(fontScale: Float): Int = if (scale(fontScale) >= 1.3f) 4 else 2
    fun detailLines(fontScale: Float): Int = if (scale(fontScale) >= 1.3f) 6 else 3
}
