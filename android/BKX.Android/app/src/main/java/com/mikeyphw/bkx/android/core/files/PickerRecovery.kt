package com.mikeyphw.bkx.android.core.files

import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Presentation only. Unknown enum values and corrupt preference records fall back safely. */
data class PickerDisplayPreferences(val sort: String = "Listing", val descending: Boolean = false,
    val foldersFirst: Boolean = false, val filter: String = "All", val layout: String = "List",
    val thumbnails: Boolean = false, val metadata: Boolean = true) {
    fun encode(): String = "2|$sort|$descending|$foldersFirst|$filter|$layout|$thumbnails|$metadata"
    companion object {
        fun decode(raw: String?): PickerDisplayPreferences {
            val parts = raw?.takeIf { it.length <= 128 }?.split('|') ?: return PickerDisplayPreferences()
            val legacy = parts.size == 5 && parts[0] == "1"
            val current = parts.size == 8 && parts[0] == "2"
            if ((!legacy && !current) || parts[1] !in setOf("Listing", "Name", "Modified", "Size", "Type") ||
                parts[2] !in setOf("true", "false") || parts[3] !in setOf("true", "false") ||
                parts[4] !in setOf("All", "Folders", "Files", "Other")) return PickerDisplayPreferences()
            if (legacy) return PickerDisplayPreferences(parts[1], parts[2] == "true", parts[3] == "true", parts[4])
            if (parts[5] !in setOf("List", "Grid", "LargeGrid") || parts[6] !in setOf("true", "false") || parts[7] !in setOf("true", "false")) return PickerDisplayPreferences()
            return PickerDisplayPreferences(parts[1], parts[2] == "true", parts[3] == "true", parts[4], parts[5], parts[6] == "true", parts[7] == "true")
        }
    }
}

data class PickerRecoveredSource(val path: String, val directory: Boolean, val size: Long?, val modified: Long?)
data class PickerInterruptedSession(val owner: String, val draftKey: String, val savedAt: Long,
    val directory: String, val entries: List<PickerRecoveredSource>)

/** Bounded, versioned, untrusted hints. Never restore grants, listing snapshots, request callbacks,
 * operation IDs, pending verification, or an executable backup draft from disk. */
object PickerRecoveryCodec {
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    const val MAX_CHARS = 131_072
    const val MAX_ENTRIES = 128
    private val keyPattern = Regex("[0-9a-f]{64}")
    private val ownerPattern = Regex("[A-Za-z0-9-]{1,128}")
    fun draftKey(fingerprint: String): String = MessageDigest.getInstance("SHA-256")
        .digest(fingerprint.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** New writes may create an absent record for their own request; transferring ownership
     * requires the exact previous owner still to be present. */
    fun canSave(currentOwner: String?, newOwner: String, expectedOwner: String?): Boolean =
        if (currentOwner == null) expectedOwner == null || expectedOwner == newOwner
        else currentOwner == expectedOwner

    // This is only a serialization bound; current Android route and capability checks are separate.
    fun pathShape(path: String): Boolean = path.length in 2..4096 && path.startsWith('/') &&
        path.none { it.isISOControl() || it == '\\' } && path == path.trim() &&
        path.drop(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private fun valid(session: PickerInterruptedSession): Boolean = ownerPattern.matches(session.owner) &&
        keyPattern.matches(session.draftKey) && session.savedAt > 0 && pathShape(session.directory) &&
        session.entries.size in 1..MAX_ENTRIES && session.entries.all {
            pathShape(it.path) && (it.size == null || it.size >= 0) && (it.modified == null || it.modified >= 0)
        } && runCatching { NativeSelectionBasket.requireDisjoint(session.entries) { it.path } }.isSuccess

    fun encode(session: PickerInterruptedSession): String {
        require(valid(session)) { "Invalid interrupted selection." }
        val raw = buildString {
            append("1\n${session.owner}\n${session.draftKey}\n${session.savedAt}\n${session.directory}\n")
            for (item in session.entries) append("${if (item.directory) "D" else "F"}\t${item.size ?: "-"}\t${item.modified ?: "-"}\t${item.path}\n")
        }
        require(raw.length <= MAX_CHARS) { "Interrupted selection exceeds its storage limit." }
        return raw
    }

    // SharedPreferences XML indentation can append spaces to a value ending in LF.
    // Frame the existing bounded canonical record as a single ASCII line, without
    // changing the logical codec, ownership checks, or the age limit.
    private const val STORAGE_PREFIX = "2:"
    const val MAX_STORED_CHARS = 2 + 4 * MAX_CHARS

    @OptIn(ExperimentalEncodingApi::class)
    fun encodeStored(session: PickerInterruptedSession): String =
        STORAGE_PREFIX + Base64.Default.encode(encode(session).encodeToByteArray(throwOnInvalidSequence = true))

    @OptIn(ExperimentalEncodingApi::class)
    fun decodeStored(stored: String?, now: Long): PickerInterruptedSession? {
        if (stored == null || stored.length > MAX_STORED_CHARS) return null
        if (!stored.startsWith(STORAGE_PREFIX)) {
            // Accept intact legacy records and ONLY the four-space indentation
            // of a direct child of the Android SharedPreferences XML map.
            return decode(stored, now) ?: if (stored.startsWith("1\n") && stored.endsWith("\n    "))
                decode(stored.dropLast(4), now) else null
        }
        return runCatching {
            val raw = Base64.Default.decode(stored.removePrefix(STORAGE_PREFIX))
                .decodeToString(throwOnInvalidSequence = true)
            val session = requireNotNull(decode(raw, now))
            require(encodeStored(session) == stored) // Reject aliases, padding drift and noncanonical records.
            session
        }.getOrNull()
    }

    fun decode(raw: String?, now: Long): PickerInterruptedSession? = runCatching {
        require(raw != null && raw.length <= MAX_CHARS && raw.endsWith('\n'))
        val lines = raw.dropLast(1).split('\n')
        require(lines.size in 6..(5 + MAX_ENTRIES) && lines[0] == "1")
        fun number(value: String): Long? = if (value == "-") null else value.toLong().also { require(it >= 0) }
        val session = PickerInterruptedSession(lines[1], lines[2], lines[3].toLong(), lines[4], lines.drop(5).map { line ->
            val fields = line.split('\t')
            require(fields.size == 4 && fields[0] in setOf("F", "D"))
            PickerRecoveredSource(fields[3], fields[0] == "D", number(fields[1]), number(fields[2]))
        })
        require(valid(session) && now >= session.savedAt && now - session.savedAt <= MAX_AGE_MS)
        session
    }.getOrNull()
}

interface PickerPreferenceStore {
    fun showHidden(): Boolean
    fun setShowHidden(value: Boolean)
    fun display(target: String): PickerDisplayPreferences
    fun setDisplay(target: String, value: PickerDisplayPreferences)
    fun interrupted(): PickerInterruptedSession?
    fun saveInterrupted(value: PickerInterruptedSession, expectedOwner: String? = value.owner): Boolean
    /** Compare owner so an old request cannot erase a newer request's selection. */
    fun clearInterrupted(owner: String)
}
