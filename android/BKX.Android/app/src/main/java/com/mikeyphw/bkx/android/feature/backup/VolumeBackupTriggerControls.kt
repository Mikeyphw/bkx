package com.mikeyphw.bkx.android.feature.backup

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.mikeyphw.bkx.android.app.ui.components.BkxSurfaceCard
import com.mikeyphw.bkx.android.automation.BkxVolumeBackupTrigger
import com.mikeyphw.bkx.android.core.files.VolumeTriggerPhase
import com.mikeyphw.bkx.android.core.files.VolumeTriggerRule
import com.mikeyphw.bkx.android.core.jobs.SavedJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Explicit opt-in, independent of schedules and shared CLI definitions. */
@Composable
internal fun VolumeBackupTriggerControls(job: SavedJob) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val choices = remember(job) { BkxVolumeBackupTrigger.choices(job) }
    var rule by remember(job.jobId) { mutableStateOf<VolumeTriggerRule?>(null) }
    var error by remember(job.jobId) { mutableStateOf<String?>(null) }
    var ready by remember(job.jobId) { mutableStateOf(false) }
    var busy by remember(job.jobId) { mutableStateOf(false) }
    var editing by remember(job.jobId) { mutableStateOf(false) }
    var selected by remember(job) { mutableStateOf(choices.firstOrNull().orEmpty()) }

    suspend fun refresh() {
        val result = withContext(Dispatchers.IO) { runCatching { BkxVolumeBackupTrigger.rule(context, job.jobId) } }
        result.onSuccess { rule = it; ready = true; error = null }
            .onFailure { ready = false; error = "Volume trigger state unavailable. No new rule was authorized." }
    }
    LaunchedEffect(job) { refresh() }
    if (choices.isEmpty() && rule == null && error == null) return
    BkxSurfaceCard {
        Text("USB / removable-volume backup trigger")
        val current = rule
        Text(when {
            !ready -> "Checking private trigger state…"
            current == null -> "Off. A saved backup with a bound volume can run once when that volume is reinserted."
            !BkxVolumeBackupTrigger.matches(job, current) -> "Job changed. Disable and authorize the current revision again."
            current.phase == VolumeTriggerPhase.Armed -> "Armed · waiting for authorized volume ${current.binding.uuid}."
            current.phase == VolumeTriggerPhase.WaitingForRemoval -> "Waiting for removal of ${current.binding.uuid}; no immediate run."
            current.phase == VolumeTriggerPhase.Queued -> "Queued · Android may delay execution."
            current.phase == VolumeTriggerPhase.Running -> "Running or awaiting recovery review. Check run history before changing this rule."
            else -> "Interrupted · review run history and storage before enabling again. No automatic retry."
        })
        error?.let { Text(it) }
        TextButton(enabled = !busy, onClick = { scope.launch { refresh() } }) { Text("Refresh trigger") }
        if (current == null) {
            Button(enabled = ready && !busy && choices.isNotEmpty(), onClick = { editing = true }) { Text("Enable on volume insertion") }
        } else {
            TextButton(enabled = ready && !busy, onClick = {
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { BkxVolumeBackupTrigger.disable(context, job.jobId) } }
                    refresh()
                    if (result.isFailure) error = "Could not safely disable the trigger. Review its state."
                    busy = false
                }
            }) { Text("Disable trigger") }
        }
    }
    if (editing) AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("Authorize automatic backup?") },
        text = {
            Column {
                Text("Connect the selected volume now. BKX will wait for a verified removal and reinsertion before running revision ${job.revision} of ${job.name}. It will not retry interrupted runs. Android may defer or block background execution.")
                choices.forEach { uuid -> FilterChip(selected = selected == uuid, onClick = { selected = uuid }, label = { Text(uuid) }) }
            }
        },
        confirmButton = {
            Button(enabled = selected in choices && !busy, onClick = {
                editing = false; busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { BkxVolumeBackupTrigger.enable(context, job, selected) } }
                    refresh()
                    if (result.isFailure) error = "Could not enable. Check the exact volume, saved paths, permissions and job revision."
                    busy = false
                }
            }) { Text("Authorize") }
        },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
    )
}
