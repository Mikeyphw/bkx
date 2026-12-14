package com.mikeyphw.bkx.android.storage

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.os.SystemClock
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.VolumeBackupTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** SDK-bound scheduling and protected-broadcast ingress. No boot replay or USB permission. */
internal object AndroidVolumeTriggerScheduler {
    private const val TOKEN = "volume_token"
    fun elapsed() = SystemClock.elapsedRealtime()
    fun token(params: JobParameters): String? = params.extras.getString(TOKEN)?.takeIf {
        it.matches(Regex("[a-f0-9]{32}")) && params.jobId in VolumeBackupTrigger.ID_RANGE
    }
    fun schedule(context: Context, service: Class<out JobService>, id: Int, token: String): Boolean {
        require(id in VolumeBackupTrigger.ID_RANGE && token.matches(Regex("[a-f0-9]{32}")))
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        val extras = PersistableBundle().apply { putString(TOKEN, token) }
        val job = JobInfo.Builder(id, ComponentName(context, service)).setExtras(extras).setMinimumLatency(0).build()
        return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
    }
    fun cancel(context: Context, id: Int) {
        require(id in VolumeBackupTrigger.ID_RANGE)
        context.getSystemService(JobScheduler::class.java)?.cancel(id)
    }
}

abstract class AndroidVolumeMediaReceiver : BroadcastReceiver() {
    protected abstract fun handleVolumeEvent(context: Context, mounted: Boolean, root: String)

    final override fun onReceive(context: Context, intent: Intent) {
        val mounted = when (intent.action) {
            Intent.ACTION_MEDIA_MOUNTED -> true
            Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL, Intent.ACTION_MEDIA_EJECT -> false
            else -> return
        }
        val root = intent.data?.takeIf { it.scheme == "file" && it.authority.isNullOrEmpty() && it.query == null && it.fragment == null }?.path ?: return
        if (RemovableVolumePolicy.publicRoot(root) != root) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { handleVolumeEvent(context.applicationContext ?: context, mounted, root) }
            catch (_: Exception) { /* Unknown state never authorizes dispatch. */ }
            finally { pending.finish() }
        }
    }
}

abstract class AndroidVolumeJobService : JobService() {
    protected abstract fun startVolumeJob(params: JobParameters): Boolean
    protected abstract fun stopVolumeJob(params: JobParameters)
    final override fun onStartJob(params: JobParameters): Boolean = startVolumeJob(params)
    final override fun onStopJob(params: JobParameters): Boolean {
        stopVolumeJob(params)
        return false // Never request replay of an interrupted mutation.
    }
    internal fun finishVolumeJob(params: JobParameters) = jobFinished(params, false)
}
