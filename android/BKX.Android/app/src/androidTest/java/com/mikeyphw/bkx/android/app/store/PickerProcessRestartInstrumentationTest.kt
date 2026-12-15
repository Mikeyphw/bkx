package com.mikeyphw.bkx.android.app.store

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.core.files.PickerInterruptedSession
import com.mikeyphw.bkx.android.core.files.PickerRecoveredSource
import com.mikeyphw.bkx.android.core.files.PickerRecoveryCodec
import java.util.UUID
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Two explicitly ordered instrumentation processes. Only synthetic, private
 * state is persisted; the host force-stops the test-only target between methods.
 * This proves recovery of durably written state, not crash-before-commit safety. */
class PickerProcessRestartInstrumentationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun nonce(): String {
        val value = InstrumentationRegistry.getArguments().getString("bkxIqRestartNonce")
        assumeTrue("Ordered matrix restart campaign only", value != null)
        return requireNotNull(value).also { check(Regex("[0-9a-f]{64}").matches(it)) }
    }
    private val name = "bkx-iq-process-restart"
    private val metadataName = "$name-meta"
    private fun record(nonce: String, timestamp: Long) = PickerInterruptedSession(
        "iq-$nonce", PickerRecoveryCodec.draftKey(nonce), timestamp, "/sdcard/Download",
        listOf(PickerRecoveredSource("/sdcard/Download/iq-synthetic.txt", false, 1, 2)),
    )

    @Test fun prepareDurablePickerRecovery() {
        val nonce = nonce()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val meta = context.getSharedPreferences(metadataName, Context.MODE_PRIVATE)
        check(prefs.all.isEmpty() && meta.all.isEmpty()) { "Stale restart fixture" }
        // Synthetic valid hint, comfortably within the age limit even if the emulator clock settles.
        val timestamp = System.currentTimeMillis() - 60_000L
        val expected = record(nonce, timestamp)
        val store = SharedPreferencesPickerStore(context, name)
        check(store.saveInterruptedDurably(expected)) { "Durable picker recovery write refused" }
        check(prefs.getString("interrupted", null) == PickerRecoveryCodec.encode(expected)) { "Prepared record bytes differ" }
        check(store.interrupted() == expected) { "Prepared picker recovery cannot decode" }
        check(meta.edit().putString("nonce", nonce).putString("process", processToken)
            .putInt("pid", android.os.Process.myPid()).putLong("timestamp", timestamp).commit())
    }

    @Test fun verifyRecoveryAfterProcessRestart() {
        val nonce = nonce()
        val meta = context.getSharedPreferences(metadataName, Context.MODE_PRIVATE)
        try {
            check(meta.getString("nonce", null) == nonce)
            val previous = requireNotNull(meta.getString("process", null))
            check(previous != processToken) { "Instrumentation process did not restart" }
            val previousPid = meta.getInt("pid", -1)
            check(previousPid > 0 && previousPid != android.os.Process.myPid()) { "Cold process PID not established" }
            val timestamp = meta.getLong("timestamp", -1)
            check(timestamp > 0)
            val store = SharedPreferencesPickerStore(context, name)
            val expected = record(nonce, timestamp)
            val raw = context.getSharedPreferences(name, Context.MODE_PRIVATE).getString("interrupted", null)
            check(raw == PickerRecoveryCodec.encode(expected)) { "Durable picker record bytes missing or changed" }
            val now = System.currentTimeMillis()
            check(now >= timestamp && now - timestamp <= PickerRecoveryCodec.MAX_AGE_MS) { "Synthetic recovery clock outside validity window" }
            check(store.interrupted() == expected) { "Persisted picker record failed recovery decoding" }
            store.clearInterrupted("unrelated-owner")
            check(store.interrupted() == expected)
            store.clearInterrupted(expected.owner)
            check(store.interrupted() == null)
        } finally {
            check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
            check(meta.edit().clear().commit())
            context.deleteSharedPreferences(name)
            context.deleteSharedPreferences(metadataName)
        }
    }

    private companion object {
        val processToken: String = UUID.randomUUID().toString()
    }
}
