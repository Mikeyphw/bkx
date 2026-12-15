package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.AndroidPathPolicy
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserEntry
import com.mikeyphw.bkx.android.core.files.FilesystemBrowserUiState
import com.mikeyphw.bkx.android.core.files.FilesystemEntryKind
import com.mikeyphw.bkx.android.core.files.StoragePathIdentity
import com.mikeyphw.bkx.android.core.files.PickerRecoveryCodec
import com.mikeyphw.bkx.android.core.files.RemovableVolumePolicy
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import java.util.Locale

/** Preview identity is tied to a current listing observation, never an access grant. */
internal data class StorageThumbnailKey(val path: String, val size: Long, val modified: Long)

internal object StorageThumbnailPolicy {
    const val SHARED_ROOT = StoragePathIdentity.PRIMARY_ROOT
    const val MAX_INPUT_BYTES = 24L * 1024 * 1024
    const val MAX_SOURCE_SIDE = 8192
    const val MAX_SOURCE_PIXELS = 32L * 1024 * 1024
    const val MAX_OUTPUT_SIDE = 256
    const val CACHE_ENTRIES = 32
    private val extensions = setOf("jpg", "jpeg", "png", "webp")
    private val mimeTypes = setOf("image/jpeg", "image/png", "image/webp")

    fun candidate(entry: FilesystemBrowserEntry, state: FilesystemBrowserUiState): StorageThumbnailKey? {
        if (!state.listingCurrent || state.requestId.isBlank() || state.volumeVerificationPending ||
            state.basketVerificationPending || state.catalogRefreshing || entry.kind != FilesystemEntryKind.File ||
            StorageDirectoryRowPolicy.resolve(entry, state).action != StorageEntryAction.Choose ||
            !PickerRecoveryCodec.pathShape(entry.path) || AndroidPathPolicy.canonicalize(entry.path) != entry.path ||
            AndroidPathPolicy.storageEndpoint(entry.path) !is StorageEndpoint.NativePath ||
            RemovableVolumePolicy.isObservedVolumePath(entry.path) ||
            RemovableVolumePolicy.observedSelection(entry.path, state.storageCatalog) != null ||
            !StoragePathIdentity.listedNativeChild(entry.path, state) ||
            entry.path.substringAfterLast('.').lowercase(Locale.ROOT) !in extensions) return null
        val path = StoragePathIdentity.key(entry.path)
        if (!path.startsWith("$SHARED_ROOT/")) return null
        val size = entry.sizeBytes?.takeIf { it in 1..MAX_INPUT_BYTES } ?: return null
        val modified = entry.modifiedAtEpochMillis?.takeIf { it >= 0 } ?: return null
        // Comparison identity is not an I/O path. The loader revalidates the raw
        // path's actual primary root before opening the descriptor.
        return StorageThumbnailKey(entry.path, size, modified)
    }

    fun sampleSize(width: Int, height: Int, mime: String?): Int? {
        if (width !in 1..MAX_SOURCE_SIDE || height !in 1..MAX_SOURCE_SIDE ||
            width.toLong() * height > MAX_SOURCE_PIXELS || mime !in mimeTypes) return null
        var sample = 1
        while ((maxOf(width, height) + sample - 1) / sample > MAX_OUTPUT_SIDE) sample *= 2
        return sample
    }

    // Android's public StructStat exposes whole seconds on API 24. Never compare size alone.
    fun matchesStat(key: StorageThumbnailKey, size: Long, modifiedSeconds: Long, regular: Boolean): Boolean =
        regular && size == key.size && modifiedSeconds == key.modified / 1000L
}
