package com.mikeyphw.bkx.android.feature.home

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.R
import com.mikeyphw.bkx.android.core.files.ExternalPickerHandler
import com.mikeyphw.bkx.android.core.files.FilesystemSelectionTarget

@Composable
internal fun StorageExternalAppRow(item: StorageExternalAppItem, expanded: Boolean, enabled: Boolean,
                                   target: FilesystemSelectionTarget, onToggle: () -> Unit, onLaunch: (ExternalPickerHandler) -> Unit) {
    val copy = storageText()
    val app = item.app
    val direct = app.directRoute
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("storage-external-app:${app.packageName}")
            .semantics { if (direct == null) stateDescription = if (expanded) copy.get(R.string.bkx_picker_expanded_e72d5d8) else copy.get(R.string.bkx_picker_collapsed_b322b65) }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = if (direct == null) copy.get(R.string.bkx_picker_choose_action_3956a83) else copy.fixed(StorageExternalAppPolicy.actionLabel(direct.action))) {
                if (direct == null) onToggle() else onLaunch(direct)
            }.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val icon = remember(item.icon) { item.icon?.asImageBitmap() }
            if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.size(36.dp))
            else Icon(painterResource(R.drawable.ic_storage_folder), contentDescription = null, modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(app.routes.joinToString(" · ") { copy.fixed(StorageExternalAppPolicy.actionLabel(it.action)) }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (direct != null) Text(copy.accessLines(StorageAccessPolicy.picker(target, direct.action)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(if (direct == null && expanded) "−" else if (LocalLayoutDirection.current == LayoutDirection.Rtl) "‹" else "›", modifier = Modifier.clearAndSetSemantics {}, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (direct == null && expanded) app.routes.forEach { route ->
            StorageLocationActionRow(copy.fixed(StorageExternalAppPolicy.actionLabel(route.action)),
                copy.accessLines(StorageAccessPolicy.picker(target, route.action)), enabled = enabled,
                onClick = { onLaunch(route) }, modifier = Modifier.padding(start = 40.dp)
                    .testTag("storage-external-route:${app.packageName}:${route.action}"))
        }
        HorizontalDivider()
    }
}
