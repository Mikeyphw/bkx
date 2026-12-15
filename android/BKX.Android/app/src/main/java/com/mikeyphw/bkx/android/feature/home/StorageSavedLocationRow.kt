package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.R

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.LocationStatus
import com.mikeyphw.bkx.android.core.files.StorageLibraryPolicy
import com.mikeyphw.bkx.android.core.files.StorageLocationRef
import com.mikeyphw.bkx.android.core.files.StorageReferenceRecovery

/** Reuse existing resolution and request-bound callbacks. Management never implies access. */
@Composable
internal fun StorageSavedLocationRow(ref: StorageLocationRef, state: FilesystemBrowserUiState, providerAvailable: Boolean,
    current: Boolean, visitedAt: Long? = null, onOpen: () -> Unit, onRemove: () -> Unit, onRepair: (() -> Unit)? = null,
    onCheckAgain: (() -> Unit)? = null, onReauthorize: (() -> Unit)? = null) {
    val copy = storageText()
    val target = state.target ?: return
    val resolved = StorageLibraryPolicy.resolve(ref, target, state.storageLibraryCatalog, state.boundary,
        state.catalogRefreshing || state.volumeVerificationPending)
    val enabled = resolved.status == LocationStatus.ReadyToCheck && providerAvailable && !state.volumeVerificationPending
    val access = StorageAccessPolicy.saved(state, ref, resolved)
    var menu by remember(state.requestId, ref) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).heightIn(min = 56.dp).semantics { selected = current }
            .clickable(enabled = enabled, role = Role.Button,
                onClickLabel = if (resolved.provider == null) copy.get(R.string.bkx_picker_open_folder_6a90840) else copy.get(R.string.bkx_picker_choose_granted_provider_8380884), onClick = onOpen)
            .padding(horizontal = 8.dp, vertical = 8.dp).testTag("storage-saved-open"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(ref.displayName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (current) Text(copy.get(R.string.bkx_picker_current_folder_1a5db52), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(copy.fixed(resolved.status.description), style = MaterialTheme.typography.bodySmall)
            StorageReferenceRecovery.guidance(resolved.status)?.let { Text(copy.fixed(it), style = MaterialTheme.typography.bodySmall) }
            if (resolved.status == LocationStatus.ReadyToCheck && resolved.provider == null && resolved.path == state.currentPath &&
                state.error != null && !state.loading) {
                Text(copy.get(R.string.bkx_picker_the_last_folder_check_failed_open_again_to_retry_0d26656), style = MaterialTheme.typography.bodySmall)
            }
            access?.let { Text(copy.accessSummary(it), style = MaterialTheme.typography.labelMedium); if (it.status.caution) Text(copy.accessDetail(it), style = MaterialTheme.typography.bodySmall) }
            visitedAt?.let { at ->
                Text(copy.get(R.string.bkx_picker_fmt_last_opened, copy.time(at)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("storage-saved-actions")
                .semantics { contentDescription = copy.get(R.string.bkx_picker_fmt_manage_location, ref.displayName) }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(if (onRepair == null) copy.get(R.string.bkx_picker_forget_a6bd489) else copy.get(R.string.bkx_picker_unpin_ee3c716)) }, onClick = { menu = false; onRemove() })
                if (onRepair != null) DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_replace_favorite_747a461)) }, enabled = providerAvailable && !state.catalogRefreshing,
                    onClick = { menu = false; onRepair() })
            }
        }
    }
    if (resolved.status != LocationStatus.ReadyToCheck && resolved.status != LocationStatus.RefreshRequired) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onCheckAgain != null) TextButton(onClick = onCheckAgain, enabled = providerAvailable,
                modifier = Modifier.testTag("storage-saved-recheck")) { Text(copy.get(R.string.bkx_picker_check_again_fb7099a)) }
            if (onReauthorize != null && StorageReferenceRecovery.canReauthorize(ref, target, resolved.status)) {
                TextButton(onClick = onReauthorize, enabled = providerAvailable,
                    modifier = Modifier.testTag("storage-saved-reauthorize")) { Text(copy.get(R.string.bkx_picker_reauthorize_9e05a17)) }
            }
        }
    }
    HorizontalDivider()
}
