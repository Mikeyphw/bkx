package com.mikeyphw.bkx.android.core.files

/** Comparison only: not a path resolver, a mount observation or an access grant.
 * Match the existing primary shared-storage convention. Never rewrite opaque URIs,
 * privileged paths, removable mounts, another Android user's root or filename case.
 * Authorization and I/O continue to use the original route and raw path. */
object StoragePathIdentity {
    const val PRIMARY_ROOT = "/storage/emulated/0"
    val primaryRoots = listOf(PRIMARY_ROOT, "/storage/self/primary", "/sdcard")

    private fun nativeShape(path: String): Boolean = path.startsWith('/') &&
        path == AndroidPathPolicy.canonicalize(path) && path.none { it.isISOControl() || it == '\\' } &&
        AndroidPathPolicy.storageEndpoint(path) is StorageEndpoint.NativePath &&
        !RemovableVolumePolicy.isObservedVolumePath(path)

    fun key(path: String): String {
        val root = primaryRoots.firstOrNull { path == it || path.startsWith("$it/") } ?: return path
        if (!nativeShape(path)) return path
        return PRIMARY_ROOT + path.removePrefix(root)
    }

    fun same(first: String, second: String): Boolean = first == second || key(first) == key(second)

    fun nativeChildOf(path: String, directory: String): Boolean {
        // A folder hint may include a terminal slash; never normalize interior traversal
        // or alter the exact published request binding.
        val parent = directory.trimEnd('/').ifEmpty { "/" }
        return nativeShape(path) && nativeShape(parent) && path != "/" &&
            same(path.substringBeforeLast('/').ifEmpty { "/" }, parent)
    }

    fun sameReference(first: StorageLocationRef?, second: StorageLocationRef?): Boolean =
        first != null && second != null && first.kind == second.kind &&
            (if (first.kind == StorageLocationKind.Local) same(first.identity, second.identity) else first.identity == second.identity)
}
