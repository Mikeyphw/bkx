package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.draw.scale

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.graphics.Bitmap
import com.mikeyphw.bkx.android.R
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState

/** Both layouts use exactly the same admitted action and selection callbacks. */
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
    layout: StorageLayout = StorageLayout.List,
    showMetadata: Boolean = true,
    thumbnailLoader: StorageThumbnailLoader? = null,
) {
    val copy = storageText()
    val row = StorageDirectoryRowPolicy.resolve(entry, state)
    val togglesFile = batchMode && row.action == StorageEntryAction.Choose
    val folderCheckbox = batchMode && row.action == StorageEntryAction.Navigate
    val enabled = if (togglesFile) batchEligible else row.action != StorageEntryAction.None &&
        (row.action != StorageEntryAction.Choose || selectionEnabled)
    val actionLabel = if (togglesFile) { if (checked) copy.get(R.string.bkx_picker_remove_from_selection_b9180d6) else copy.get(R.string.bkx_picker_select_file_5928602) } else when (row.action) {
        StorageEntryAction.Navigate -> copy.get(R.string.bkx_picker_open_folder_6a90840)
        StorageEntryAction.Choose -> copy.fixed(StorageSelectionUiPolicy.fileAction(state.target))
        StorageEntryAction.None -> null
    }
    val textColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    val iconColor = if (enabled && row.glyph == StorageEntryGlyph.Folder) MaterialTheme.colorScheme.primary else textColor
    val details = buildList {
        if (!enabled && row.unavailable == null) add(copy.get(R.string.bkx_picker_fmt_entry_unavailable))
        if (showMetadata) {
            add(copy.fixed(row.kindLabel))
            row.sizeBytes?.let { add(copy.bytes(it)) }
            row.modifiedAtEpochMillis?.let { add(copy.time(it)) }
        }
        row.unavailable?.let { add(copy.fixed(it)) } // Never hide access or freshness warnings.
    }.joinToString(" · ")
    val interaction = Modifier.testTag("storage-entry:${entry.path}")
        .semantics {
            contentDescription = copy.get(R.string.bkx_picker_fmt_entry_description, copy.fixed(row.kindLabel), entry.path)
            if (!enabled) stateDescription = row.unavailable?.let(copy::fixed) ?: copy.get(R.string.bkx_picker_fmt_entry_unavailable)
        }
        .then(if (togglesFile) Modifier.toggleable(value = checked, enabled = enabled, role = Role.Checkbox,
            onValueChange = { onToggle() }) else Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = actionLabel) {
            when (row.action) {
                StorageEntryAction.Navigate -> onNavigate(entry.path)
                StorageEntryAction.Choose -> onChoose(entry.path)
                StorageEntryAction.None -> Unit
            }
        })
    val previewKey = if (thumbnailLoader != null) StorageThumbnailPolicy.candidate(entry, state) else null
    val previewSize = when (layout) {
        StorageLayout.List -> if (previewKey != null) 48.dp else 24.dp
        StorageLayout.Grid -> 64.dp
        StorageLayout.LargeGrid -> 112.dp
    }
    val title: @Composable () -> Unit = {
        Text(entry.name.ifBlank { entry.path }, style = MaterialTheme.typography.bodyLarge, color = textColor,
            maxLines = StoragePickerAccessibilityPolicy.nameLines(LocalDensity.current.fontScale), overflow = TextOverflow.Ellipsis)
        if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = StoragePickerAccessibilityPolicy.detailLines(LocalDensity.current.fontScale), overflow = TextOverflow.Ellipsis)
        if (!batchMode && selectionEnabled && row.action == StorageEntryAction.Choose) Text(copy.fixed(StorageSelectionUiPolicy.fileAction(state.target)),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
    }
    val folderToggle: @Composable () -> Unit = {
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = batchEligible,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-folder-check:${entry.path}").semantics {
                contentDescription = copy.get(if (checked) R.string.bkx_picker_fmt_remove_folder_name else R.string.bkx_picker_fmt_select_folder_name, entry.name.ifBlank { entry.path })
            })
    }
    val preview: @Composable () -> Unit = {
        // Changing the loader/key removes the previous bitmap immediately, even before the
        // asynchronous producer starts. An icon remains for unsupported or failed previews.
        key(thumbnailLoader, previewKey) {
            val bitmap by produceState<Bitmap?>(null) {
                if (thumbnailLoader != null && previewKey != null) value = thumbnailLoader.load(previewKey)
            }
            Box(Modifier.size(previewSize), contentAlignment = Alignment.Center) {
                val image = bitmap
                if (image != null) Image(image.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.size(previewSize).testTag("storage-thumbnail:${entry.path}"), contentScale = ContentScale.Fit)
                else Icon(painterResource(row.glyph.drawable()), contentDescription = null,
                    modifier = Modifier.size(if (layout == StorageLayout.List) 24.dp else 40.dp), tint = iconColor)
            }
        }
    }
    if (layout == StorageLayout.List) {
        Column(Modifier.fillMaxWidth()) {
            // Folder checkbox is a sibling, not nested in the navigation touch target.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 56.dp).then(interaction).padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    preview()
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) { title() }
                    if (togglesFile) Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                    else if (row.action == StorageEntryAction.Navigate && !folderCheckbox)
                        Icon(painterResource(R.drawable.ic_storage_chevron), contentDescription = null,
                            modifier = Modifier.size(20.dp).scale(scaleX = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (folderCheckbox) folderToggle()
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    } else {
        OutlinedCard(Modifier.fillMaxWidth().padding(4.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(min = 112.dp).then(interaction).padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { preview() }
                title()
                if (togglesFile) Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            }
            if (folderCheckbox) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                folderToggle()
                Text(copy.get(R.string.bkx_picker_select_folder_2ed6bf9), modifier = Modifier.weight(1f).padding(end = 8.dp).clearAndSetSemantics {}, style = MaterialTheme.typography.labelSmall)
            }
        }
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
