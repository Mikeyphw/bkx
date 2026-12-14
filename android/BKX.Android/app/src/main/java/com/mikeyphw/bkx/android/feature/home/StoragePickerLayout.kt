package com.mikeyphw.bkx.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A full-window modal surface. Only the body scrolls; no screen-height constants or nested
 * unbounded lists. Compact screens switch between panes; expanded screens expose both.
 * Insets are consumed here, inside the dialog window, rather than inherited from the app. */
@Composable
internal fun StoragePickerLayout(
    title: String,
    locationsRequested: Boolean,
    onToggleLocations: () -> Unit,
    onCancel: () -> Unit,
    allowFolderSelection: Boolean,
    canUseFolder: Boolean,
    onUseFolder: () -> Unit,
    currentFolderLabel: String,
    locations: @Composable () -> Unit,
    browser: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier.fillMaxSize().testTag("storage-picker-screen"), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val viewportHeightDp = maxHeight.value
            val viewport = StoragePickerViewport.resolve(maxWidth.value, viewportHeightDp, locationsRequested)
            // Capture constraints in their own receiver scope before entering Column/Row DSLs.
            val showConfirmationPath = viewport.showsConfirmationPath(allowFolderSelection, viewportHeightDp)
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("storage-picker-header"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(title, modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (viewport != StoragePickerViewport.Expanded) {
                        TextButton(onClick = onToggleLocations, modifier = Modifier.testTag("storage-picker-switch-pane")) {
                            Text(if (viewport == StoragePickerViewport.Locations) "Browse" else "Locations")
                        }
                    }
                }
                HorizontalDivider()
                if (viewport == StoragePickerViewport.Expanded) {
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Box(Modifier.weight(0.36f).fillMaxSize()) { locations() }
                        VerticalDivider()
                        Box(Modifier.weight(0.64f).fillMaxSize()) { browser() }
                    }
                } else {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (viewport.showsBrowser) browser() else locations()
                    }
                }
                HorizontalDivider()
                Surface(tonalElevation = 3.dp) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("storage-picker-footer")) {
                        // Keep the confirmation target in view without consuming the file list's height.
                        if (showConfirmationPath) {
                            Text(currentFolderLabel, style = MaterialTheme.typography.labelMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().testTag("storage-picker-confirmation-path"))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = onCancel, modifier = Modifier.weight(1f).testTag("storage-picker-cancel")) {
                                Text("Cancel")
                            }
                            if (viewport.showsFolderAction(allowFolderSelection)) {
                                Button(onClick = onUseFolder, enabled = canUseFolder,
                                    modifier = Modifier.weight(1.6f).testTag("storage-picker-confirm-folder")) {
                                    Text("Use this folder")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
