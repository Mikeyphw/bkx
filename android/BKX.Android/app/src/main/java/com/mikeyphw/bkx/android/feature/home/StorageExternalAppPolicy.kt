package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.ExternalPickerPolicy
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget
import java.util.Locale

internal data class StorageExternalApp(
    val packageName: String,
    val label: String,
    val routes: List<ExternalPickerHandler>,
) {
    val description: String get() = routes.joinToString(" · ") { StorageExternalAppPolicy.actionLabel(it.action) }
    val directRoute: ExternalPickerHandler? get() = routes.singleOrNull()
}

/** Presentation only: group exact eligible components, never manufacture a new route or grant. */
internal object StorageExternalAppPolicy {
    fun actionLabel(action: ExternalPickerAction): String = when (action) {
        ExternalPickerAction.OpenDocument -> "Select files"
        ExternalPickerAction.OpenTree -> "Select folder"
        ExternalPickerAction.GetContent -> "Import files"
    }

    fun actionDetail(action: ExternalPickerAction, target: FilesystemSelectionTarget): String =
        StorageAccessPolicy.picker(target, action).lines.joinToString("\n")

    fun groups(target: FilesystemSelectionTarget, ownPackage: String, handlers: List<ExternalPickerHandler>,
               labels: Map<String, String>): List<StorageExternalApp> {
        val raw = ExternalPickerPolicy.choices(target, ownPackage, handlers).groupBy { it.packageName }.map { (pkg, routes) ->
            val label = labels[pkg].orEmpty().filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                .trim().take(100).trim().takeUnless { it.equals(pkg, ignoreCase = true) }.orEmpty()
            StorageExternalApp(pkg, label.ifBlank { "File app" }, routes)
        }
        val used = mutableSetOf<String>()
        return raw.map { app ->
            var label = app.label
            var suffix = 2
            while (!used.add(label.lowercase(Locale.ROOT))) label = "${app.label} ($suffix)".also { suffix++ }
            app.copy(label = label)
        }
    }
}
