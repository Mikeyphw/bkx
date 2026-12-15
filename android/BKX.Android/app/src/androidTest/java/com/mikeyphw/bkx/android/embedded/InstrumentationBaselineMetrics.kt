package com.mikeyphw.bkx.android.embedded

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject

/** Observations only. No timing threshold or production dependency. A fresh
 * invocation nonce binds the private measurement file to its exact test case. */
internal class InstrumentationBaselineMetrics(private val context: Context) {
    private val nonce = InstrumentationRegistry.getArguments().getString("bkxIqNonce")
    val enabled get() = nonce != null
    private val values = linkedMapOf<String, Long>()
    fun now(): Long = SystemClock.elapsedRealtimeNanos()
    fun elapsed(name: String, start: Long) = value(name, now() - start)
    fun value(name: String, number: Long) {
        if (nonce != null) {
            check(number >= 0 && values.put(name, number) == null)
        }
    }
    fun finish() {
        if (nonce == null) return
        check(Regex("[0-9a-f]{64}").matches(nonce))
        value("app_pss_kib", Debug.getPss())
        val metrics = JSONObject()
        values.forEach { (key, value) -> metrics.put(key, value) }
        val receipt = JSONObject().put("nonce", nonce).put("metrics", metrics)
        val output = context.filesDir.resolve("bkx-iq-metrics.json")
        check(!output.exists()) { "Stale performance receipt" }
        val tmp = File.createTempFile("bkx-iq-metrics-", ".tmp", context.filesDir)
        try {
            tmp.outputStream().use { stream ->
                stream.write(receipt.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            check(tmp.renameTo(output)) { "Performance receipt publication failed" }
        } finally {
            if (tmp.exists()) check(tmp.delete())
        }
    }
}
