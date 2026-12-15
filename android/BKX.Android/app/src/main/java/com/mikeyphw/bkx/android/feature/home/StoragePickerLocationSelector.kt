package com.mikeyphw.bkx.android.feature.home

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import com.mikeyphw.bkx.android.R
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StorageLocationHeader(page: StorageLocationPage, refreshing: Boolean, onBack: () -> Unit, onRefresh: () -> Unit) {
    val copy = storageText()
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("storage-location-header"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (page != StorageLocationPage.Main) TextButton(onClick = onBack, modifier = Modifier.testTag("storage-location-back")) { Text(copy.get(R.string.bkx_picker_back_76900f1)) }
        Text(copy.fixed(page.title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).semantics { heading() },
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (page == StorageLocationPage.Main) IconButton(onClick = onRefresh, enabled = !refreshing,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-location-refresh")) {
            Icon(painterResource(R.drawable.ic_storage_refresh), contentDescription = if (refreshing) copy.get(R.string.bkx_picker_refreshing_storage_locations_e92653b) else copy.get(R.string.bkx_picker_refresh_storage_locations_1391d9f))
        }
    }
    HorizontalDivider()
}

@Composable
internal fun StorageLocationSectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp).semantics { heading() })
}

@Composable
internal fun StorageLocationActionRow(label: String, detail: String?, enabled: Boolean = true, current: Boolean = false,
                                      onClick: () -> Unit, modifier: Modifier = Modifier) {
    val copy = storageText()
    val color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { selected = current }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = color)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (current) Text(copy.get(R.string.bkx_picker_current_e0d1b68), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (!current && enabled) Text(if (LocalLayoutDirection.current == LayoutDirection.Rtl) "‹" else "›", modifier = Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge, color = color)
    }
    HorizontalDivider()
}

@Composable
internal fun StorageCatalogLocationRow(item: StorageLocationItem, onOpen: () -> Unit, onPin: (() -> Unit)?, pinEnabled: Boolean, replacing: Boolean) {
    val copy = storageText()
    StorageLocationActionRow(copy.locationLabel(item), copy.locationDetails(item), item.enabled, item.current, onOpen,
        Modifier.testTag("storage-location-choice:${item.choice.path}"))
    if (onPin != null) TextButton(onClick = onPin, enabled = pinEnabled,
        modifier = Modifier.testTag("storage-location-pin:${item.choice.path}")) {
        Text(if (replacing) copy.get(R.string.bkx_picker_replace_favorite_with_this_provider_5ae1c08) else copy.get(R.string.bkx_picker_pin_granted_provider_b2eb0a7))
    }
}
