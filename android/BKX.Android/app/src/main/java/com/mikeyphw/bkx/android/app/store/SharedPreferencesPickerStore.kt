package com.mikeyphw.bkx.android.app.store

import android.content.Context
import com.mikeyphw.bkx.android.core.files.PickerDisplayPreferences
import com.mikeyphw.bkx.android.core.files.PickerInterruptedSession
import com.mikeyphw.bkx.android.core.files.PickerPreferenceStore
import com.mikeyphw.bkx.android.core.files.PickerRecoveryCodec

/** Private app-local storage; app backup/device transfer already excludes shared preferences.
 * Writes use apply to avoid blocking picker interactions on disk. A killed process may lose the
 * most recent write; recovery is optional and never an authorization or a job transaction. */
class SharedPreferencesPickerStore(context: Context, preferenceName: String = "bkx_picker_v1") : PickerPreferenceStore {
    private val prefs = (context.applicationContext ?: context).getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
    override fun showHidden(): Boolean = runCatching { prefs.getBoolean("hidden", true) }.getOrDefault(true)
    override fun setShowHidden(value: Boolean) { prefs.edit().putBoolean("hidden", value).apply() }
    override fun display(target: String): PickerDisplayPreferences = PickerDisplayPreferences.decode(
        runCatching { prefs.getString("display:$target", null) }.getOrNull())
    override fun setDisplay(target: String, value: PickerDisplayPreferences) {
        prefs.edit().putString("display:$target", value.encode()).apply()
    }
    override fun interrupted(): PickerInterruptedSession? = synchronized(lock) {
        val raw = runCatching { prefs.getString("interrupted", null) }.getOrNull()
        val decoded = PickerRecoveryCodec.decodeStored(raw, System.currentTimeMillis())
        if (decoded == null && prefs.contains("interrupted")) prefs.edit().remove("interrupted").apply()
        decoded
    }
    override fun saveInterrupted(value: PickerInterruptedSession, expectedOwner: String?): Boolean =
        saveInterruptedInternal(value, expectedOwner, durable = false)

    /** For explicit off-main-thread durable recovery qualification. Interactive writes stay asynchronous. */
    internal fun saveInterruptedDurably(value: PickerInterruptedSession, expectedOwner: String? = value.owner): Boolean =
        saveInterruptedInternal(value, expectedOwner, durable = true)

    private fun saveInterruptedInternal(value: PickerInterruptedSession, expectedOwner: String?, durable: Boolean): Boolean = synchronized(lock) {
        val current = interrupted()
        if (!PickerRecoveryCodec.canSave(current?.owner, value.owner, expectedOwner)) return@synchronized false
        val encoded = runCatching { PickerRecoveryCodec.encodeStored(value) }.getOrNull() ?: return@synchronized false
        val edit = prefs.edit().putString("interrupted", encoded)
        if (durable) edit.commit() else { edit.apply(); true }
    }
    override fun clearInterrupted(owner: String) {
        synchronized(lock) {
            if (interrupted()?.owner == owner) prefs.edit().remove("interrupted").apply()
        }
    }
    private companion object { val lock = Any() }
}
