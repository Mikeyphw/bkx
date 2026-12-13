package com.mikeyphw.bkx.android.files

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.mikeyphw.bkx.android.core.files.ExternalPickerAction
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.ExternalPickerPolicy
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget

/** Discovery is advisory. Actual returned URI grants and provider I/O remain authoritative. */
object AndroidExternalPicker {
    fun request(target: FilesystemSelectionTarget, action: ExternalPickerAction): Intent {
        require(action in ExternalPickerPolicy.actions(target)) { "External picker is not supported for this operation." }
        return when (action) {
            ExternalPickerAction.OpenDocument -> SafIntentFactory.openDocument(multiple = ExternalPickerPolicy.multiple(target, action))
            ExternalPickerAction.OpenTree -> SafIntentFactory.openTree(write = target.destination)
            ExternalPickerAction.GetContent -> Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, ExternalPickerPolicy.multiple(target, action))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun discover(context: Context, target: FilesystemSelectionTarget): List<ExternalPickerHandler> {
        val manager = context.packageManager
        val handlers = ExternalPickerPolicy.actions(target).flatMap { action ->
            val intent = request(target, action)
            val matches = if (Build.VERSION.SDK_INT >= 33) {
                manager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            matches.mapNotNull { match ->
                val info = match.activityInfo ?: return@mapNotNull null
                if (!info.exported || !info.enabled || !info.applicationInfo.enabled) return@mapNotNull null
                val requiredPermission = info.permission
                if (requiredPermission != null && context.checkSelfPermission(requiredPermission) != PackageManager.PERMISSION_GRANTED) return@mapNotNull null
                val label = runCatching { match.loadLabel(manager).toString().filterNot { it.isISOControl() }.trim().take(100) }
                    .getOrDefault("").ifBlank { info.packageName }
                runCatching { ExternalPickerHandler(info.packageName, info.name, label, action) }.getOrNull()
            }
        }
        return ExternalPickerPolicy.choices(target, context.packageName, handlers)
    }

    fun launchIntent(context: Context, target: FilesystemSelectionTarget, handler: ExternalPickerHandler): Intent {
        // Re-resolve the exact selected route: uninstall, update, disable and target changes fail closed.
        val available = discover(context, target).any {
            it.packageName == handler.packageName && it.activityName == handler.activityName && it.action == handler.action
        }
        check(available) { "The selected file app is no longer available." }
        return request(target, handler.action).setComponent(ComponentName(handler.packageName, handler.activityName))
    }

    fun resultFlags(action: ExternalPickerAction, returnedFlags: Int): Int =
        if (ExternalPickerPolicy.mayRetainGrant(action, returnedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)) returnedFlags
        else returnedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION.inv()
}
