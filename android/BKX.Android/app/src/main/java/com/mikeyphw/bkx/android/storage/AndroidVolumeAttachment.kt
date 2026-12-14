package com.mikeyphw.bkx.android.storage

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import com.mikeyphw.bkx.android.core.files.VolumeAttachment
import com.mikeyphw.bkx.android.core.files.VolumeBackupTrigger
import com.mikeyphw.bkx.android.core.files.StorageCatalogEntry
import java.io.File
import java.util.Locale

/** Read-only public SDK observation; mountinfo is a generation check, not authorization. */
internal class AndroidVolumeAttachment(context: Context) {
    private val app = context.applicationContext ?: context
    private val manager = requireNotNull(app.getSystemService(StorageManager::class.java))

    fun observe(uuid: String, catalog: List<StorageCatalogEntry>, write: Boolean): VolumeAttachment? = runCatching {
        val endpoint = VolumeBackupTrigger.exactVolume(uuid, catalog, write) ?: return null
        val path = File(endpoint.mountPath)
        if (path.canonicalFile != path || !path.isDirectory || !path.canRead() || !path.canExecute() || (write && !path.canWrite())) return null
        val volume = manager.getStorageVolume(path) ?: return null
        if (!volume.isRemovable || volume.isPrimary || volume.uuid?.lowercase(Locale.ROOT) != uuid ||
            (volume.state != Environment.MEDIA_MOUNTED && (write || volume.state != Environment.MEDIA_MOUNTED_READ_ONLY))) return null
        val mount = currentMountId(path.path) ?: return null
        val stat = Os.lstat(path.path)
        if (!OsConstants.S_ISDIR(stat.st_mode) || currentMountId(path.path) != mount) return null
        VolumeAttachment(uuid, path.path, mount, stat.st_dev, stat.st_ino)
    }.getOrNull()

    /** Unknown, duplicated or inaccessible platform observations are NOT absence. */
    fun absent(uuid: String, root: String): Boolean = runCatching {
        val all = manager.storageVolumes
        if (all.none { it.isPrimary }) return false
        val matches = all.filter { it.isRemovable && !it.isPrimary && it.uuid?.lowercase(Locale.ROOT) == uuid }
        val gone = setOf(Environment.MEDIA_UNMOUNTED, Environment.MEDIA_REMOVED, Environment.MEDIA_BAD_REMOVAL)
        val liveAtPath = manager.getStorageVolume(File(root))
        val rows = mountRows() ?: return false
        if (rows.any { it.split(' ').getOrNull(4) == root }) return false
        (liveAtPath == null || liveAtPath.state in gone) && (matches.isEmpty() || (matches.size == 1 && matches.single().state in gone))
    }.getOrDefault(false)

    private fun currentMountId(path: String): Long? = mountRows()?.let { VolumeBackupTrigger.mountId(path, it) }

    private fun mountRows(): List<String>? = File("/proc/self/mountinfo").bufferedReader().use { reader ->
        val lines = mutableListOf<String>()
        var bytes = 0
        while (true) {
            val line = reader.readLine() ?: break
            bytes += line.length
            if (lines.size >= 8192 || bytes > 2 * 1024 * 1024) return null
            lines += line
        }
        lines.takeIf { it.isNotEmpty() }
    }
}
