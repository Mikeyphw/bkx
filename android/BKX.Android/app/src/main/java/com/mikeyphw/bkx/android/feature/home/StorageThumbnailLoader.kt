package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.StoragePathIdentity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** In-memory, listing-owned cache. No provider, remote, elevated route, or disk cache.
 * Bounds probing and decoding run off the UI thread. The global gate also bounds overlapping
 * cancelled listing loads, since native bitmap decoding itself is not interruptible. */
internal class StorageThumbnailLoader {
    private val cache = LinkedHashMap<StorageThumbnailKey, Bitmap?>(32, 0.75f, true)

    private var closed = false
    fun close() = synchronized(cache) { closed = true; cache.clear() }

    suspend fun load(key: StorageThumbnailKey): Bitmap? = withContext(Dispatchers.IO) {
        synchronized(cache) { if (closed || cache.containsKey(key)) return@withContext cache[key] }
        gate.withPermit {
            ensureActive()
            synchronized(cache) { if (closed || cache.containsKey(key)) return@withPermit cache[key] }
            val result = try { decode(key) } catch (_: Exception) { null }
            ensureActive()
            synchronized(cache) {
                if (closed) return@withPermit null
                cache[key] = result
                while (cache.size > StorageThumbnailPolicy.CACHE_ENTRIES) cache.remove(cache.keys.first())
            }
            result
        }
    }

    private fun decode(key: StorageThumbnailKey): Bitmap? {
        // Reject symlink indirection within shared storage. Check the opened descriptor's real
        // target before decoding, not just the original path (which may have been replaced).
        val root = StorageThumbnailPolicy.SHARED_ROOT
        val observedRoot = StoragePathIdentity.primaryRoots.firstOrNull { key.path.startsWith("$it/") } ?: return null
        val canonicalRoot = File(root).canonicalPath
        // An alias can refer to a different Android user or namespace. Do not
        // open the primary-user path instead of the listed one, and never
        // treat a comparison alias as proof of the underlying storage route.
        if (File(observedRoot).canonicalPath != canonicalRoot) return null
        val expected = canonicalRoot + key.path.removePrefix(observedRoot)
        if (File(key.path).canonicalPath != expected) return null
        val fd = Os.open(key.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            ParcelFileDescriptor.dup(fd).use { opened ->
                if (Os.readlink("/proc/self/fd/${opened.fd}") != expected) return null
                fun current(): Boolean {
                    val stat = Os.fstat(opened.fileDescriptor)
                    return StorageThumbnailPolicy.matchesStat(key, stat.st_size, stat.st_mtime, OsConstants.S_ISREG(stat.st_mode))
                }
                if (!current()) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(opened.fileDescriptor, null, bounds)
                val sample = StorageThumbnailPolicy.sampleSize(bounds.outWidth, bounds.outHeight, bounds.outMimeType) ?: return null
                if (!current()) return null
                Os.lseek(opened.fileDescriptor, 0L, OsConstants.SEEK_SET)
                val bitmap = BitmapFactory.decodeFileDescriptor(opened.fileDescriptor, null, BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }) ?: return null
                if (!current() || bitmap.width > StorageThumbnailPolicy.MAX_OUTPUT_SIDE ||
                    bitmap.height > StorageThumbnailPolicy.MAX_OUTPUT_SIDE || bitmap.allocationByteCount >
                    StorageThumbnailPolicy.MAX_OUTPUT_SIDE * StorageThumbnailPolicy.MAX_OUTPUT_SIDE * 4) {
                    bitmap.recycle()
                    return null
                }
                return bitmap
            }
        } finally { Os.close(fd) }
    }

    private companion object { val gate = Semaphore(2) }
}
