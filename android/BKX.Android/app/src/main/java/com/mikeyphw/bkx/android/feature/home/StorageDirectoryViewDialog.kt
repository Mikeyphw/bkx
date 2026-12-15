package com.mikeyphw.bkx.android.feature.home

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

import com.mikeyphw.bkx.android.R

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
    val copy = storageText()
    var draft by remember(options) { mutableStateOf(options) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(copy.get(R.string.bkx_picker_view_options_1d55ff7)) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(copy.get(R.string.bkx_picker_searches_and_sorts_this_folder_across_all_pages_0f72a33), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = draft.query, onValueChange = { draft = draft.copy(query = it.take(256)) },
                    label = { Text(copy.get(R.string.bkx_picker_find_by_name_0ca4f58)) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("storage-search-query"))
                StorageViewChoice(copy.get(R.string.bkx_picker_sort_by_c912902), draft.sort, StorageSort.values().toList(), { copy.fixed(it.label) }, "storage-sort-choice") { draft = draft.copy(sort = it) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-sort-descending")
                    .toggleable(value = draft.descending, enabled = draft.sort != StorageSort.Listing, role = Role.Checkbox,
                        onValueChange = { draft = draft.copy(descending = it) }), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.descending, onCheckedChange = null, enabled = draft.sort != StorageSort.Listing)
                    Text(copy.get(R.string.bkx_picker_descending_79479a6))
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-sort-folders-first")
                    .toggleable(value = draft.foldersFirst, role = Role.Checkbox, onValueChange = { draft = draft.copy(foldersFirst = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.foldersFirst, onCheckedChange = null)
                    Text(copy.get(R.string.bkx_picker_folders_first_6f94fb6))
                }
                StorageViewChoice(copy.get(R.string.bkx_picker_show_0df6f1c), draft.filter, StorageKindFilter.values().toList(), { copy.fixed(it.label) }, "storage-kind-filter") { draft = draft.copy(filter = it) }
                Text(copy.get(R.string.bkx_picker_advanced_filters_this_folder_only_58f377c), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(value = draft.advanced.extensions,
                    onValueChange = { draft = draft.copy(advanced = draft.advanced.copy(extensions = it.take(129))) },
                    label = { Text(copy.get(R.string.bkx_picker_extensions_e_g_jpg_tar_gz_9523614)) }, singleLine = true,
                    isError = StorageAdvancedFilter.extensionTokens(draft.advanced.extensions) == null,
                    modifier = Modifier.fillMaxWidth().testTag("storage-extension-filter"))
                if (StorageAdvancedFilter.extensionTokens(draft.advanced.extensions) == null)
                    Text(copy.get(R.string.bkx_picker_use_up_to_16_comma_separated_literal_extensions_9c1522b), color = MaterialTheme.colorScheme.error)
                StorageViewChoice(copy.get(R.string.bkx_picker_file_size_ff04429), draft.advanced.size, StorageSizeFilter.entries, { copy.fixed(it.label) }, "storage-size-filter") {
                    draft = draft.copy(advanced = draft.advanced.copy(size = it))
                }
                StorageViewChoice(copy.get(R.string.bkx_picker_modified_e8ce5dc), draft.advanced.age, StorageAgeFilter.entries, { copy.fixed(it.label) }, "storage-age-filter") {
                    draft = draft.copy(advanced = draft.advanced.copy(age = it, anchorMillis = if (it == StorageAgeFilter.Any) 0L else System.currentTimeMillis()))
                }
                Text(copy.get(R.string.bkx_picker_size_and_extension_filters_match_files_only_unkn_4a08700), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { draft = draft.copy(advanced = StorageAdvancedFilter()) }, modifier = Modifier.testTag("storage-advanced-clear")) { Text(copy.get(R.string.bkx_picker_clear_advanced_filters_1858cb1)) }
                StorageViewChoice(copy.get(R.string.bkx_picker_layout_a511909), draft.layout, StorageLayout.entries, { copy.fixed(it.label) }, "storage-layout-choice") { draft = draft.copy(layout = it) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-thumbnails-toggle")
                    .toggleable(value = draft.thumbnails, role = Role.Checkbox, onValueChange = { draft = draft.copy(thumbnails = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.thumbnails, onCheckedChange = null)
                    Text(copy.get(R.string.bkx_picker_image_thumbnails_local_shared_storage_only_7a53f4d))
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-metadata-toggle")
                    .toggleable(value = draft.metadata, role = Role.Checkbox, onValueChange = { draft = draft.copy(metadata = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.metadata, onCheckedChange = null)
                    Text(copy.get(R.string.bkx_picker_show_file_details_7bdb795))
                }
                TextButton(onClick = { draft = StorageViewOptions() }, modifier = Modifier.testTag("storage-view-reset")) { Text(copy.get(R.string.bkx_picker_reset_view_options_2cd49f6)) }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(draft.copy(advanced = draft.advanced.copy(anchorMillis = when {
            draft.advanced.age == StorageAgeFilter.Any -> 0L
            draft.advanced.age == options.advanced.age && draft.advanced.anchorMillis == options.advanced.anchorMillis -> options.advanced.anchorMillis
            else -> System.currentTimeMillis()
        }))) }, enabled = draft.advanced.valid, modifier = Modifier.testTag("storage-view-apply")) { Text(copy.get(R.string.bkx_picker_apply_31e392d)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(copy.get(R.string.bkx_picker_cancel_19766ed)) } },
    )
}

@Composable
private fun <T> StorageViewChoice(label: String, selected: T, values: List<T>, title: (T) -> String, tag: String, onSelect: (T) -> Unit) {
    val copy = storageText()
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag).semantics { contentDescription = copy.get(R.string.bkx_picker_fmt_option_value, label, title(selected)); stateDescription = copy.fixed(if (open) "Expanded" else "Collapsed") }) { Text(title(selected)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            values.forEach { value ->
                val isSelected = value == selected
                DropdownMenuItem(text = { Text(title(value)) }, modifier = Modifier.semantics { this.selected = isSelected }, onClick = { open = false; onSelect(value) })
            }
        }
    }
}
