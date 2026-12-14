package com.mikeyphw.bkx.android.core.files

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

const val MAX_PROVIDER_STAGED_BYTES = 8L * 1024L * 1024L * 1024L
private val stagingLeaseIdPattern = Regex("item-[0-9]+-[0-9a-f]+")
internal const val PROVIDER_LEASE_MARKER = ".bkx-active-lease"

/** A provider cannot exceed the caller's remaining batch budget, even if its size is unknown. */
internal data class ProviderStreamCopy(val bytes: Long, val sha256: String)
internal fun copyBoundedProviderStream(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long,
    checkpoint: () -> Unit = {},
    beforeWrite: (Int) -> Unit = {},
): ProviderStreamCopy {
    require(maxBytes in 0..MAX_PROVIDER_STAGED_BYTES)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    var bytes = 0L
    while (true) {
        checkpoint()
        val count = input.read(buffer)
        if (count < 0) break
        check(count in 1..buffer.size) { "Provider stream made no valid read progress." }
        check(count.toLong() <= maxBytes - bytes) { "Provider document exceeds the staging size limit." }
        beforeWrite(count)
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        bytes += count
    }
    return ProviderStreamCopy(bytes, digest.digest().joinToString("") { "%02x".format(it) })
}

internal fun providerLeaseDirectory(root: File, id: String): File? {
    if (!stagingLeaseIdPattern.matches(id)) return null
    return runCatching {
        val canonicalRoot = root.canonicalFile
        val dir = File(canonicalRoot, id)
        dir.takeIf { it.canonicalFile == it }
    }.getOrNull()
}

/** The staged path must be an existing direct child of the exact private, unexpired lease. */
internal fun validProviderLease(root: File, id: String, path: String, expiry: Long, now: Long): Boolean {
    if (expiry <= now || !File(path).isAbsolute) return false
    val dir = providerLeaseDirectory(root, id) ?: return false
    return runCatching {
        val marker = File(dir, PROVIDER_LEASE_MARKER)
        val requested = File(path)
        val file = File(dir, requested.name)
        // Android may expose its private cache root through an app-owned alias.
        // Accept only that exact spelling or the canonical direct child, never
        // a sibling lease, dot traversal or a symlink in the requested path.
        val original = File(File(root.absoluteFile, id), requested.name)
        (path == file.path || path == original.path) && file.canonicalFile == file &&
            marker.canonicalFile == marker && marker.isFile && marker.length() in 1L..20L &&
            marker.readText().toLongOrNull() == expiry && file != marker &&
            (file.isFile || file.isDirectory)
    }.getOrDefault(false)
}
