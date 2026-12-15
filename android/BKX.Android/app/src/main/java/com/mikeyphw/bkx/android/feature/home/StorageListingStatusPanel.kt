package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun StorageListingStatusPanel(status: StorageListingStatus, onAction: (StorageListingAction) -> Unit) {
    val phase = status.phase
    if (phase == StorageListingPhase.Ready) return
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("storage-listing-status"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (phase.busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(phase.title, style = MaterialTheme.typography.titleSmall,
                    color = if (phase.caution) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("storage-listing-phase:${phase.name}"))
                Text(phase.guidance, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                status.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        }
        val action = phase.action
        val label = when (action) {
            StorageListingAction.None -> null
            StorageListingAction.ChooseLocation -> "Choose location"
            StorageListingAction.RetryListing -> "Retry listing"
            StorageListingAction.RefreshLocations -> "Refresh locations"
            StorageListingAction.ClearFilter -> "Clear search and filter"
        }
        if (label != null) TextButton(onClick = { onAction(action) }, modifier = Modifier.testTag("storage-listing-action:${action.name}")) { Text(label) }
    }
}
