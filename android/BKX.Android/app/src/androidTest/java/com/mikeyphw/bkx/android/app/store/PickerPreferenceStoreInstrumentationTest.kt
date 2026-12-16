package com.mikeyphw.bkx.android.app.store

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.mikeyphw.bkx.android.core.files.*
import org.junit.Test

class PickerPreferenceStoreInstrumentationTest {
    @Test fun preferencesAndOwnerBoundRecoverySurviveStoreRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "bkx-picker-test-${java.util.UUID.randomUUID()}"
        try {
            val first = SharedPreferencesPickerStore(context, name)
            val second = SharedPreferencesPickerStore(context, name)
            val display = PickerDisplayPreferences("Size", true, true, "Files", "LargeGrid", true, false)
            first.setShowHidden(false)
            first.setDisplay("BackupSource", display)
            check(!second.showHidden())
            check(second.display("BackupSource") == display)
            check(second.display("Archive") == PickerDisplayPreferences())
            val record = PickerInterruptedSession("old", PickerRecoveryCodec.draftKey("draft"), System.currentTimeMillis(),
                "/sdcard/Download", listOf(PickerRecoveredSource("/sdcard/Download/a", false, 1, 2)))
            check(first.saveInterrupted(record))
            check(second.interrupted() == record)
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            check(prefs.getString("interrupted", null) == PickerRecoveryCodec.encodeStored(record))
            // Reproduce the exact legacy XML indentation suffix. The next legitimate
            // owner-bound write must publish the new storage envelope.
            check(prefs.edit().putString("interrupted", PickerRecoveryCodec.encode(record) + "    ").commit())
            check(second.interrupted() == record)
            val next = record.copy(owner = "new")
            check(second.saveInterrupted(next, "old"))
            check(prefs.getString("interrupted", null) == PickerRecoveryCodec.encodeStored(next))
            first.clearInterrupted("old")
            check(first.interrupted() == next)
            check(!first.saveInterrupted(record))
            second.clearInterrupted("new")
            check(first.interrupted() == null)
            check(!first.saveInterrupted(next, "old"))
            // Wrong type/corrupt payloads fail closed without crashing the picker.
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putInt("interrupted", 7).apply()
            check(first.interrupted() == null)
            check(!context.getSharedPreferences(name, Context.MODE_PRIVATE).contains("interrupted"))
        } finally {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteSharedPreferences(name)
        }
    }
}
