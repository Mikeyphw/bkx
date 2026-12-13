package com.mikeyphw.bkx.android.core.files

import java.io.InputStream
import java.io.OutputStream

/** Ephemeral process transport, never an Android URI or persisted job reference. */
internal data class ProviderDescriptorOffer(val socketName: String, val nonceHex: String) {
    init {
        require(Regex("bkx-provider-[0-9a-f]{32}").matches(socketName)) { "Invalid provider descriptor socket name." }
        require(Regex("[0-9a-f]{64}").matches(nonceHex) && nonceHex.any { it != '0' }) { "Invalid provider descriptor nonce." }
    }
    fun nonce(): ByteArray = ByteArray(32) { index -> nonceHex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    // Avoid accidental disclosure in diagnostics.
    override fun toString(): String = "ProviderDescriptorOffer(<redacted>)"
}

internal object ProviderDescriptorProtocol {
    const val VERSION = 1
    const val HANDSHAKE_TIMEOUT_MS = 10_000

    /** Descriptor rights must be attached to the version byte only. */
    fun completeHandshake(offer: ProviderDescriptorOffer, output: OutputStream, input: InputStream) {
        output.write(offer.nonce())
        output.flush()
        check(input.read() == VERSION) { "Go did not acknowledge the provider descriptor." }
    }
}
