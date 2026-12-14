package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
        title = { Text("Search and sort") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Searches and sorts loaded entries in this folder. Load more entries to extend the results.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = draft.query, onValueChange = { draft = draft.copy(query = it.take(256)) },
                    label = { Text("Find by name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("storage-search-query"))
                StorageViewChoice("Sort by", draft.sort, StorageSort.values().toList(), { it.label }, "storage-sort-choice") { draft = draft.copy(sort = it) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.descending, onCheckedChange = { draft = draft.copy(descending = it) }, enabled = draft.sort != StorageSort.Listing,
                        modifier = Modifier.testTag("storage-sort-descending"))
                    Text("Descending")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.foldersFirst, onCheckedChange = { draft = draft.copy(foldersFirst = it) }, modifier = Modifier.testTag("storage-sort-folders-first"))
                    Text("Folders first")
                }
                StorageViewChoice("Show", draft.filter, StorageKindFilter.values().toList(), { it.label }, "storage-kind-filter") { draft = draft.copy(filter = it) }
                TextButton(onClick = { draft = StorageViewOptions() }, modifier = Modifier.testTag("storage-view-reset")) { Text("Reset search and sorting") }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(draft) }, modifier = Modifier.testTag("storage-view-apply")) { Text("Apply") } },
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
