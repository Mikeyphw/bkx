package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp

@Composable
internal fun StorageDirectoryViewDialog(
    options: StorageViewOptions,
    onDismiss: () -> Unit,
    onApply: (StorageViewOptions) -> Unit,
) {
    var draft by remember(options) { mutableStateOf(options) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("View options") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Searches and sorts this folder across all pages. Sort and kind choices are remembered for this picker; search text is folder-local. Loading may take time for large or remote folders; you can pause and resume.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = draft.query, onValueChange = { draft = draft.copy(query = it.take(256)) },
                    label = { Text("Find by name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("storage-search-query"))
                StorageViewChoice("Sort by", draft.sort, StorageSort.values().toList(), { it.label }, "storage-sort-choice") { draft = draft.copy(sort = it) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-sort-descending")
                    .toggleable(value = draft.descending, enabled = draft.sort != StorageSort.Listing, role = Role.Checkbox,
                        onValueChange = { draft = draft.copy(descending = it) }), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.descending, onCheckedChange = null, enabled = draft.sort != StorageSort.Listing)
                    Text("Descending")
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-sort-folders-first")
                    .toggleable(value = draft.foldersFirst, role = Role.Checkbox, onValueChange = { draft = draft.copy(foldersFirst = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.foldersFirst, onCheckedChange = null)
                    Text("Folders first")
                }
                StorageViewChoice("Show", draft.filter, StorageKindFilter.values().toList(), { it.label }, "storage-kind-filter") { draft = draft.copy(filter = it) }
                Text("Advanced filters (this folder only)", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(value = draft.advanced.extensions,
                    onValueChange = { draft = draft.copy(advanced = draft.advanced.copy(extensions = it.take(129))) },
                    label = { Text("Extensions, e.g. jpg, tar.gz") }, singleLine = true,
                    isError = StorageAdvancedFilter.extensionTokens(draft.advanced.extensions) == null,
                    modifier = Modifier.fillMaxWidth().testTag("storage-extension-filter"))
                if (StorageAdvancedFilter.extensionTokens(draft.advanced.extensions) == null)
                    Text("Use up to 16 comma-separated literal extensions (128 characters total), without wildcards.", color = MaterialTheme.colorScheme.error)
                StorageViewChoice("File size", draft.advanced.size, StorageSizeFilter.entries, { it.label }, "storage-size-filter") {
                    draft = draft.copy(advanced = draft.advanced.copy(size = it))
                }
                StorageViewChoice("Modified", draft.advanced.age, StorageAgeFilter.entries, { it.label }, "storage-age-filter") {
                    draft = draft.copy(advanced = draft.advanced.copy(age = it, anchorMillis = if (it == StorageAgeFilter.Any) 0L else System.currentTimeMillis()))
                }
                Text("Size and extension filters match files only. Unknown metadata is excluded when a corresponding filter is active. Date ranges are measured when applied.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { draft = draft.copy(advanced = StorageAdvancedFilter()) }, modifier = Modifier.testTag("storage-advanced-clear")) { Text("Clear advanced filters") }
                StorageViewChoice("Layout", draft.layout, StorageLayout.entries, { it.label }, "storage-layout-choice") { draft = draft.copy(layout = it) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-thumbnails-toggle")
                    .toggleable(value = draft.thumbnails, role = Role.Checkbox, onValueChange = { draft = draft.copy(thumbnails = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.thumbnails, onCheckedChange = null)
                    Text("Image thumbnails (local shared storage only)")
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-metadata-toggle")
                    .toggleable(value = draft.metadata, role = Role.Checkbox, onValueChange = { draft = draft.copy(metadata = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.metadata, onCheckedChange = null)
                    Text("Show file details")
                }
                TextButton(onClick = { draft = StorageViewOptions() }, modifier = Modifier.testTag("storage-view-reset")) { Text("Reset view options") }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(draft.copy(advanced = draft.advanced.copy(anchorMillis = when {
            draft.advanced.age == StorageAgeFilter.Any -> 0L
            draft.advanced.age == options.advanced.age && draft.advanced.anchorMillis == options.advanced.anchorMillis -> options.advanced.anchorMillis
            else -> System.currentTimeMillis()
        }))) }, enabled = draft.advanced.valid, modifier = Modifier.testTag("storage-view-apply")) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun <T> StorageViewChoice(label: String, selected: T, values: List<T>, title: (T) -> String, tag: String, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag(tag)) { Text(title(selected)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            values.forEach { value -> DropdownMenuItem(text = { Text(title(value)) }, onClick = { open = false; onSelect(value) }) }
        }
    }
}
