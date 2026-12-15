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
        val timestamp = System.currentTimeMillis()
        val store = SharedPreferencesPickerStore(context, name)
        check(store.saveInterrupted(record(nonce, timestamp)))
        // SharedPreferences commit waits for this instance's pending apply.
        check(prefs.edit().commit())
        check(meta.edit().putString("nonce", nonce).putString("process", processToken).putLong("timestamp", timestamp).commit())
    }

    @Test fun verifyRecoveryAfterProcessRestart() {
        val nonce = nonce()
        val meta = context.getSharedPreferences(metadataName, Context.MODE_PRIVATE)
        try {
            check(meta.getString("nonce", null) == nonce)
            val previous = requireNotNull(meta.getString("process", null))
            check(previous != processToken) { "Instrumentation process did not restart" }
            val timestamp = meta.getLong("timestamp", -1)
            check(timestamp > 0)
            val store = SharedPreferencesPickerStore(context, name)
            val expected = record(nonce, timestamp)
            check(store.interrupted() == expected)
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
