package com.mikeyphw.bkx.android.files

import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.mikeyphw.bkx.android.core.files.RecoveryDirectoryIdentity
import com.mikeyphw.bkx.android.core.files.RecoveryDirectoryIo
import com.mikeyphw.bkx.android.core.files.syncRecoveryDirectory
import java.io.File
import java.io.FileDescriptor

/** Public Android SDK APIs. O_CLOEXEC is public from API 27. The Linux O_DIRECTORY constant is not
 * public. O_NOFOLLOW rejects final symlinks and O_NONBLOCK avoids hanging on
 * a substituted FIFO; fstat proves the actual opened object. */
internal fun requireAndroidRecoveryDirectorySupport() {
    check(Build.VERSION.SDK_INT >= 27) { "Durable provider output requires Android 8.1 or newer." }
}

internal fun syncAndroidRecoveryDirectory(directory: File) {
    requireAndroidRecoveryDirectorySupport()
    syncRecoveryDirectory(directory, AndroidDirectoryIo)
}

private object AndroidDirectoryIo : RecoveryDirectoryIo<FileDescriptor> {
    private fun identity(stat: StructStat) = RecoveryDirectoryIdentity(stat.st_dev, stat.st_ino, OsConstants.S_ISDIR(stat.st_mode))
    override fun entry(path: String) = identity(Os.lstat(path))
    override fun open(path: String): FileDescriptor {
        // Keep the public API guard at the call site for SDK lint and runtime.
        if (Build.VERSION.SDK_INT < 27) throw UnsupportedOperationException("Durable provider output requires Android 8.1 or newer.")
        return Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
    }
    override fun descriptor(handle: FileDescriptor) = identity(Os.fstat(handle))
    override fun sync(handle: FileDescriptor) = Os.fsync(handle)
    override fun close(handle: FileDescriptor) = Os.close(handle)
}
