package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikeyphw.bkx.android.R
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState

/** One lazy item, one touch target. No extra provider or filesystem requests. */
@Composable
internal fun StorageDirectoryEntryRow(
    entry: FilesystemBrowserEntry,
    state: FilesystemBrowserUiState,
    onNavigate: (String) -> Unit,
    onChoose: (String) -> Unit,
    batchMode: Boolean = false,
    batchEligible: Boolean = false,
    checked: Boolean = false,
    onToggle: () -> Unit = {},
    selectionEnabled: Boolean = true,
) {
    val row = StorageDirectoryRowPolicy.resolve(entry, state)
    val togglesFile = batchMode && row.action == StorageEntryAction.Choose
    val folderCheckbox = batchMode && row.action == StorageEntryAction.Navigate
    val enabled = if (togglesFile) batchEligible else row.action != StorageEntryAction.None &&
        (row.action != StorageEntryAction.Choose || selectionEnabled)
    val actionLabel = if (togglesFile) { if (checked) "Remove from selection" else "Select file" } else when (row.action) {
        StorageEntryAction.Navigate -> "Open folder"
        StorageEntryAction.Choose -> StorageSelectionUiPolicy.fileAction(state.target)
        StorageEntryAction.None -> null
    }
    val textColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    val details = buildList {
        row.sizeBytes?.let { add(formatBytes(it)) }
        row.modifiedAtEpochMillis?.let { add(formatTime(it)) }
        row.unavailable?.let { add(it) }
    }.joinToString(" · ")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .testTag("storage-entry:${entry.path}")
                .semantics { contentDescription = "${row.kindLabel}: ${entry.path}" }
                .then(if (togglesFile) Modifier.toggleable(value = checked, enabled = enabled, role = Role.Checkbox,
                    onValueChange = { onToggle() }) else Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = actionLabel) {
                    when (row.action) {
                        StorageEntryAction.Navigate -> onNavigate(entry.path)
                        StorageEntryAction.Choose -> onChoose(entry.path)
                        StorageEntryAction.None -> Unit
                    }
                }).padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(painterResource(row.glyph.drawable()), contentDescription = null, modifier = Modifier.size(24.dp),
                tint = if (enabled && row.glyph == StorageEntryGlyph.Folder) MaterialTheme.colorScheme.primary else textColor)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.name.ifBlank { entry.path }, style = MaterialTheme.typography.bodyLarge, color = textColor,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (!batchMode && selectionEnabled && row.action == StorageEntryAction.Choose) Text(StorageSelectionUiPolicy.fileAction(state.target),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
            if (togglesFile) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            } else if (folderCheckbox) {
                Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = batchEligible,
                    modifier = Modifier.testTag("storage-folder-check:${entry.path}").semantics {
                        contentDescription = if (checked) "Remove folder ${entry.name} from selection" else "Select folder ${entry.name}"
                    })
            } else when (row.action) {
                StorageEntryAction.Navigate -> Icon(painterResource(R.drawable.ic_storage_chevron), contentDescription = null,
                    modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                StorageEntryAction.Choose -> Unit
                StorageEntryAction.None -> Unit
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

private fun StorageEntryGlyph.drawable(): Int = when (this) {
    StorageEntryGlyph.Folder -> R.drawable.ic_storage_folder
    StorageEntryGlyph.Archive -> R.drawable.ic_storage_archive
    StorageEntryGlyph.Image -> R.drawable.ic_storage_image
    StorageEntryGlyph.Media -> R.drawable.ic_storage_media
    StorageEntryGlyph.Document -> R.drawable.ic_storage_document
    StorageEntryGlyph.File -> R.drawable.ic_storage_file
    StorageEntryGlyph.Link -> R.drawable.ic_storage_link
    StorageEntryGlyph.Unavailable -> R.drawable.ic_storage_unavailable
}
