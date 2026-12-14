package com.mikeyphw.bkx.android.core.files

import java.io.File

internal data class RecoveryDirectoryIdentity(val device: Long, val inode: Long, val directory: Boolean)

internal interface RecoveryDirectoryIo<D> {
    fun entry(path: String): RecoveryDirectoryIdentity
    fun open(path: String): D
    fun descriptor(handle: D): RecoveryDirectoryIdentity
    fun sync(handle: D)
    fun close(handle: D)
}

/** The directory is app-private. Refuse aliases or changed identities and
 * propagate synchronization failures instead of acknowledging recovery. */
internal fun <D> syncRecoveryDirectory(directory: File, io: RecoveryDirectoryIo<D>) {
    val path = directory.absoluteFile
    check(path == path.canonicalFile) { "Recovery journal directory is aliased." }
    val expected = io.entry(path.path)
    check(expected.directory) { "Recovery journal target is not a directory." }
    val handle = io.open(path.path)
    var failure: Throwable? = null
    try {
        check(io.descriptor(handle) == expected && io.entry(path.path) == expected) {
            "Recovery journal directory identity changed."
        }
        io.sync(handle)
        check(io.entry(path.path) == expected) { "Recovery journal directory changed during synchronization." }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try { io.close(handle) } catch (closeError: Throwable) {
            if (failure != null) failure.addSuppressed(closeError) else throw closeError
        }
    }
}
