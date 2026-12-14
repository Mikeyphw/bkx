package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import com.mikeyphw.bkx.android.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Pinned above the directory list; only the horizontal breadcrumb strip scrolls. */
@Composable
internal fun StoragePickerNavigationBar(
    navigation: StoragePickerNavigation,
    currentPath: String,
    showHidden: Boolean,
    refreshing: Boolean,
    onNavigate: (String) -> Unit,
    onEnterPath: () -> Unit,
    onToggleHidden: () -> Unit,
    onRefreshLocations: () -> Unit,
    favorite: StorageFavoriteAction? = null,
    onFavorite: () -> Unit = {},
    onOpenFavorites: (() -> Unit)? = null,
    onOpenRecent: (() -> Unit)? = null,
    onOpenViewOptions: (() -> Unit)? = null,
    canToggleHidden: Boolean = currentPath.isNotBlank(),
) {
    val crumbs = navigation.breadcrumbs
    val scroll = rememberLazyListState()
    LaunchedEffect(crumbs) {
        if (crumbs.isNotEmpty()) scroll.scrollToItem(crumbs.lastIndex)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("storage-picker-navigation")) {
        val compactHeight = maxHeight < 200.dp
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = { navigation.parent?.let(onNavigate) },
                    enabled = navigation.parent != null,
                    modifier = (if (compactHeight) Modifier else Modifier.weight(1f)).testTag("storage-picker-up"),
                ) { Text("Up") }
                if (compactHeight) {
                    StorageBreadcrumbStrip(crumbs, scroll, onNavigate, Modifier.weight(1f))
                } else {
                    TextButton(onClick = onEnterPath, modifier = Modifier.weight(1f).testTag("storage-picker-enter-path")) {
                        Text("Path")
                    }
                }
                if (favorite != null) StorageFavoriteToggle(favorite, onFavorite)
                StorageNavigationMenu(currentPath, showHidden, refreshing, compactHeight,
                    onEnterPath, onToggleHidden, onRefreshLocations, onOpenFavorites, onOpenRecent, onOpenViewOptions, canToggleHidden,
                    if (compactHeight) Modifier else Modifier.weight(1f))
            }
            if (!compactHeight) StorageBreadcrumbStrip(crumbs, scroll, onNavigate, Modifier.fillMaxWidth())
            HorizontalDivider()
        }
    }
}

@Composable
private fun StorageNavigationMenu(
    currentPath: String,
    showHidden: Boolean,
    refreshing: Boolean,
    includePath: Boolean,
    onEnterPath: () -> Unit,
    onToggleHidden: () -> Unit,
    onRefreshLocations: () -> Unit,
    onOpenFavorites: (() -> Unit)?,
    onOpenRecent: (() -> Unit)?,
    onOpenViewOptions: (() -> Unit)?,
    canToggleHidden: Boolean,
    modifier: Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { menuOpen = true }, modifier = (if (includePath) Modifier else Modifier.fillMaxWidth()).testTag("storage-picker-more")) {
            Text("More")
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (includePath) DropdownMenuItem(
                text = { Text("Enter path") },
                onClick = { menuOpen = false; onEnterPath() },
                modifier = Modifier.testTag("storage-picker-enter-path"),
            )
            if (onOpenFavorites != null) DropdownMenuItem(text = { Text("Favorites") },
                onClick = { menuOpen = false; onOpenFavorites() }, modifier = Modifier.testTag("storage-browser-favorites"))
            if (onOpenRecent != null) DropdownMenuItem(text = { Text("Recent locations") },
                onClick = { menuOpen = false; onOpenRecent() }, modifier = Modifier.testTag("storage-browser-recent"))
            if (onOpenViewOptions != null) DropdownMenuItem(text = { Text("Search and sort") },
                enabled = currentPath.isNotBlank(), onClick = { menuOpen = false; onOpenViewOptions() }, modifier = Modifier.testTag("storage-view-options"))
            DropdownMenuItem(
                text = { Text(if (showHidden) "Hide dotfiles" else "Show dotfiles") },
                enabled = canToggleHidden,
                onClick = { menuOpen = false; onToggleHidden() }, modifier = Modifier.testTag("storage-toggle-hidden"),
            )
            DropdownMenuItem(
                text = { Text(if (refreshing) "Refreshing storage…" else "Refresh storage locations") },
                enabled = !refreshing,
                onClick = { menuOpen = false; onRefreshLocations() },
            )
        }
    }
}

@Composable
private fun StorageBreadcrumbStrip(
    crumbs: List<StorageBreadcrumb>,
    scroll: LazyListState,
    onNavigate: (String) -> Unit,
    modifier: Modifier,
) {
    if (crumbs.isEmpty()) {
        Text("Choose a storage location", modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    } else {
        LazyRow(
            state = scroll,
            modifier = modifier.testTag("storage-picker-breadcrumbs"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(crumbs, key = { _, crumb -> crumb.path }) { index, crumb ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (index != 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (index == crumbs.lastIndex) {
                        Text(crumb.label, modifier = Modifier.widthIn(max = 240.dp).padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("storage-picker-current-crumb").semantics { contentDescription = "Current folder: ${crumb.path}" },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge)
                    } else {
                        TextButton(onClick = { onNavigate(crumb.path) }, modifier = Modifier.widthIn(max = 240.dp)
                            .testTag("storage-picker-crumb-$index").semantics { contentDescription = "Open ${crumb.path}" }) {
                            Text(crumb.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StorageFavoriteToggle(action: StorageFavoriteAction, onToggle: () -> Unit) {
    IconButton(onClick = onToggle, enabled = action.enabled,
        modifier = Modifier.testTag("storage-current-favorite").semantics { selected = action.pinned }) {
        Icon(painterResource(if (action.pinned) R.drawable.ic_storage_star_filled else R.drawable.ic_storage_star),
            contentDescription = action.label)
    }
}
