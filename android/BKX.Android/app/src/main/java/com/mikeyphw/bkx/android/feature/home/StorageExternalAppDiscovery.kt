package com.mikeyphw.bkx.android.feature.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import com.mikeyphw.bkx.android.files.AndroidExternalPicker

internal data class StorageExternalAppItem(val app: StorageExternalApp, val icon: Bitmap? = null)

/** Called off the main thread. Do not enumerate installed packages or activities beyond the
 * existing eligible picker discovery. A failed icon/label lookup never changes route authority. */
@Suppress("DEPRECATION")
internal fun discoverStorageExternalApps(context: Context, target: FilesystemSelectionTarget): List<StorageExternalAppItem> {
    val handlers = AndroidExternalPicker.discover(context, target)
    val manager = context.packageManager
    val labels = mutableMapOf<String, String>()
    val icons = mutableMapOf<String, Bitmap>()
    for (pkg in handlers.map { it.packageName }.distinct()) {
        val info = try { manager.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
        try { labels[pkg] = manager.getApplicationLabel(info).toString() } catch (_: Exception) { }
        try {
            val drawable = manager.getApplicationIcon(info).mutate()
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
            icons[pkg] = bitmap
        } catch (_: Exception) { /* presentation fallback */ }
    }
    return StorageExternalAppPolicy.groups(target, context.packageName, handlers, labels).map {
        StorageExternalAppItem(it, icons[it.packageName])
    }
}
