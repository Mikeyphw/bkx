package com.mikeyphw.bkx.android.feature.home

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.draw.scale

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.AlertDialog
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
    onBack: (() -> Unit)? = null,
    onForward: (() -> Unit)? = null,
    onOpenHistory: (() -> Unit)? = null,
    historyEnabled: Boolean = true,
    forceCompact: Boolean = false,
) {
    val copy = storageText()
    val crumbs = navigation.breadcrumbs
    var showAncestors by remember(currentPath) { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    LaunchedEffect(crumbs) {
        if (crumbs.isNotEmpty()) scroll.scrollToItem(crumbs.lastIndex)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("storage-picker-navigation")) {
        val fontScale = LocalDensity.current.fontScale
        val compactHeight = forceCompact || StoragePickerAdaptivePolicy.compactNavigation(maxWidth.value, maxHeight.value, fontScale)
        val showHistoryButtons = !compactHeight && maxWidth.value >= 440f * fontScale.coerceAtLeast(1f)
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = { navigation.parent?.let(onNavigate) }, enabled = navigation.parent != null,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-picker-up")) {
                    Icon(painterResource(R.drawable.ic_storage_up), contentDescription = copy.get(R.string.bkx_picker_go_to_parent_folder_7d4c500))
                }
                if (showHistoryButtons && onOpenHistory != null) {
                    IconButton(onClick = { onBack?.invoke() }, enabled = onBack != null && historyEnabled,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-picker-history-back")) {
                        Icon(painterResource(R.drawable.ic_storage_back), modifier = Modifier.scale(scaleX = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f), contentDescription = copy.get(R.string.bkx_picker_previous_visited_folder_0241301))
                    }
                    IconButton(onClick = { onForward?.invoke() }, enabled = onForward != null && historyEnabled,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-picker-history-forward")) {
                        Icon(painterResource(R.drawable.ic_storage_forward), modifier = Modifier.scale(scaleX = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f), contentDescription = copy.get(R.string.bkx_picker_next_visited_folder_7ee9532))
                    }
                }
                if (compactHeight) {
                    StorageBreadcrumbStrip(crumbs, scroll, onNavigate, Modifier.weight(1f))
                } else {
                    TextButton(onClick = onEnterPath, modifier = Modifier.weight(1f).sizeIn(minHeight = 48.dp).testTag("storage-picker-enter-path")) {
                        Text(copy.get(R.string.bkx_picker_path_62fa5a5))
                    }
                }
                if (favorite != null) StorageFavoriteToggle(favorite, onFavorite)
                StorageNavigationMenu(currentPath, showHidden, refreshing, compactHeight,
                    onEnterPath, onToggleHidden, onRefreshLocations, onOpenFavorites, onOpenRecent, onOpenViewOptions, canToggleHidden,
                    Modifier, onBack, onForward, onOpenHistory, historyEnabled,
                    if (crumbs.size > 1) ({ showAncestors = true }) else null)
            }
            if (!compactHeight) StorageBreadcrumbStrip(crumbs, scroll, onNavigate, Modifier.fillMaxWidth())
            HorizontalDivider()
        }
    }
    if (showAncestors) AlertDialog(
        onDismissRequest = { showAncestors = false },
        title = { Text(copy.get(R.string.bkx_picker_folder_ancestors_224ec6a)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                itemsIndexed(crumbs.dropLast(1), key = { _, crumb -> crumb.path }) { index, crumb ->
                    TextButton(onClick = { showAncestors = false; onNavigate(crumb.path) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-picker-ancestor-$index")) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(copy.crumbLabel(crumb), style = MaterialTheme.typography.bodyLarge)
                            Text(crumb.path, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showAncestors = false }) { Text(copy.get(R.string.bkx_picker_close_7d9eb7a)) } },
    )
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
    onBack: (() -> Unit)?,
    onForward: (() -> Unit)?,
    onOpenHistory: (() -> Unit)?,
    historyEnabled: Boolean,
    onOpenAncestors: (() -> Unit)?,
) {
    val copy = storageText()
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        IconButton(onClick = { menuOpen = true }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-picker-more")) {
            Icon(painterResource(R.drawable.ic_storage_more), contentDescription = copy.get(R.string.bkx_picker_more_navigation_options_35329d5))
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (onOpenHistory != null) {
                DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_back_to_previous_folder_82b6311)) }, enabled = onBack != null && historyEnabled,
                    onClick = { menuOpen = false; onBack?.invoke() }, modifier = Modifier.testTag("storage-history-menu-back"))
                DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_forward_to_next_folder_238c494)) }, enabled = onForward != null && historyEnabled,
                    onClick = { menuOpen = false; onForward?.invoke() }, modifier = Modifier.testTag("storage-history-menu-forward"))
                DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_navigation_history_8ea697b)) }, enabled = historyEnabled,
                    onClick = { menuOpen = false; onOpenHistory() }, modifier = Modifier.testTag("storage-history-menu-open"))
            }
            if (onOpenAncestors != null) DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_folder_ancestors_224ec6a)) },
                onClick = { menuOpen = false; onOpenAncestors() }, modifier = Modifier.testTag("storage-ancestors-menu-open"))
            if (includePath) DropdownMenuItem(
                text = { Text(copy.get(R.string.bkx_picker_enter_path_05f855b)) },
                onClick = { menuOpen = false; onEnterPath() },
                modifier = Modifier.testTag("storage-picker-enter-path"),
            )
            if (onOpenFavorites != null) DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_favorites_7a1f2a8)) },
                onClick = { menuOpen = false; onOpenFavorites() }, modifier = Modifier.testTag("storage-browser-favorites"))
            if (onOpenRecent != null) DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_recent_locations_9a0e60a)) },
                onClick = { menuOpen = false; onOpenRecent() }, modifier = Modifier.testTag("storage-browser-recent"))
            if (onOpenViewOptions != null) DropdownMenuItem(text = { Text(copy.get(R.string.bkx_picker_view_options_1d55ff7)) },
                enabled = currentPath.isNotBlank(), onClick = { menuOpen = false; onOpenViewOptions() }, modifier = Modifier.testTag("storage-view-options"))
            DropdownMenuItem(
                text = { Text(if (showHidden) copy.get(R.string.bkx_picker_hide_dotfiles_6f372c9) else copy.get(R.string.bkx_picker_show_dotfiles_13e0a8d)) },
                enabled = canToggleHidden,
                onClick = { menuOpen = false; onToggleHidden() }, modifier = Modifier.testTag("storage-toggle-hidden"),
            )
            DropdownMenuItem(
                text = { Text(if (refreshing) copy.get(R.string.bkx_picker_refreshing_storage_7558b68) else copy.get(R.string.bkx_picker_refresh_storage_locations_1391d9f)) },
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
    val copy = storageText()
    if (crumbs.isEmpty()) {
        Text(copy.get(R.string.bkx_picker_choose_a_storage_location_b969eca), modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    } else {
        LazyRow(
            state = scroll,
            modifier = modifier.testTag("storage-picker-breadcrumbs"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(crumbs, key = { _, crumb -> crumb.path }) { index, crumb ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (index != 0) Text(if (LocalLayoutDirection.current == LayoutDirection.Rtl) "‹" else "›", modifier = Modifier.clearAndSetSemantics {}, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (index == crumbs.lastIndex) {
                        Text(copy.crumbLabel(crumb), modifier = Modifier.widthIn(max = 240.dp).padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("storage-picker-current-crumb").semantics { contentDescription = copy.get(R.string.bkx_picker_fmt_current_folder_path, crumb.path) },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge)
                    } else {
                        TextButton(onClick = { onNavigate(crumb.path) }, modifier = Modifier.widthIn(min = 48.dp, max = 240.dp).sizeIn(minHeight = 48.dp)
                            .testTag("storage-picker-crumb-$index").semantics { contentDescription = copy.get(R.string.bkx_picker_fmt_open_path, crumb.path) }) {
                            Text(copy.crumbLabel(crumb), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StorageFavoriteToggle(action: StorageFavoriteAction, onToggle: () -> Unit) {
    val copy = storageText()
    IconButton(onClick = onToggle, enabled = action.enabled,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("storage-current-favorite").semantics { selected = action.pinned; stateDescription = if (action.pinned) copy.get(R.string.bkx_picker_favorite_ea713ec) else copy.get(R.string.bkx_picker_not_a_favorite_aa73e3e) }) {
        Icon(painterResource(if (action.pinned) R.drawable.ic_storage_star_filled else R.drawable.ic_storage_star),
            contentDescription = copy.fixed(action.label))
    }
}
