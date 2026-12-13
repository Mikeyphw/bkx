package com.mikeyphw.bkx.android.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/** Foreground picker observation only. No USB permissions, mounts or background job triggers. */
object AndroidStorageVolumeWatcher {
    fun observe(context: Context, changed: () -> Unit): AutoCloseable {
        val app = context.applicationContext ?: context
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addAction(Intent.ACTION_MEDIA_CHECKING)
            addAction(Intent.ACTION_MEDIA_NOFS)
            addAction(Intent.ACTION_MEDIA_UNMOUNTABLE)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action?.let(filter::hasAction) == true && intent.data?.scheme == "file") changed()
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { registerCallback(app, changed) }.getOrNull() else null
        return AutoCloseable {
            callback?.let { runCatching { it.close() } }
            if (registered) runCatching { app.unregisterReceiver(receiver) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun registerCallback(context: Context, changed: () -> Unit): AutoCloseable? {
        val manager = context.getSystemService(StorageManager::class.java) ?: return null
        val callback = object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) = changed()
        }
        manager.registerStorageVolumeCallback(ContextCompat.getMainExecutor(context), callback)
        return AutoCloseable { manager.unregisterStorageVolumeCallback(callback) }
    }
}
