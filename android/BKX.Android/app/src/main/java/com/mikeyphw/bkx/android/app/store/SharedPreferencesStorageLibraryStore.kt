package com.mikeyphw.bkx.android.app.store

import android.content.Context
import com.mikeyphw.bkx.android.core.files.StorageLibrary
import com.mikeyphw.bkx.android.core.files.StorageLibraryStore
import com.mikeyphw.bkx.android.core.files.StorageLibraryWriteFence
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Private, bounded data. A failed/corrupt read is not an empty list eligible for overwrite. */
class SharedPreferencesStorageLibraryStore(context: Context) : StorageLibraryStore {
    private val prefs = (context.applicationContext ?: context).getSharedPreferences("bkx_storage_library_v1", Context.MODE_PRIVATE)
    private val json = Json { encodeDefaults = true }
    override fun read(): StorageLibrary = synchronized(lock) { readLocked() }
    private fun readLocked(): StorageLibrary {
        fence.checkReadable()
        val raw = prefs.getString("library", null) ?: return StorageLibrary()
        require(raw.length <= MAX_CHARS) { "Storage library exceeds its bound." }
        return json.decodeFromString<StorageLibrary>(raw)
    }
    override fun update(transform: (StorageLibrary) -> StorageLibrary): StorageLibrary = synchronized(lock) {
        val updated = transform(readLocked())
        val encoded = json.encodeToString(updated)
        require(encoded.length <= MAX_CHARS)
        fence.commit { prefs.edit().putString("library", encoded).commit() }
        updated
    }
    private companion object { val lock = Any(); val fence = StorageLibraryWriteFence(); const val MAX_CHARS = 2_000_000 }
}
