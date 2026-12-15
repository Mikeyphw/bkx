package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

import com.mikeyphw.bkx.android.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp

/** A compact, textual status rather than a green success badge for unverified access. */
@Composable
internal fun StorageAccessIndicator(access: StorageAccessPresentation) {
    val copy = storageText()
    var expanded by remember(access) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("storage-access-indicator")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(copy.fixed(access.route), style = MaterialTheme.typography.labelMedium)
                Text(copy.fixed(access.status.label), style = MaterialTheme.typography.bodySmall,
                    color = if (access.status.caution) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp).testTag("storage-access-details").semantics { stateDescription = copy.fixed(if (expanded) "Expanded" else "Collapsed") }) {
                Text(if (expanded) copy.get(R.string.bkx_picker_hide_details_c9722a7) else copy.get(R.string.bkx_picker_details_45989de))
            }
        }
        if (expanded) Text(copy.accessDetail(access), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("storage-access-explanation"))
    }
}
