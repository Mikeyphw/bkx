package com.mikeyphw.bkx.android.core.files

import org.junit.Test

class PickerRecoveryTest {
    private val now = 1_800_000_000_000L
    private val record = PickerInterruptedSession("storage-picker-1234", PickerRecoveryCodec.draftKey("draft"), now,
        "/storage/emulated/0/Download", listOf(
            PickerRecoveredSource("/storage/emulated/0/Download/a ç.txt", false, 17, 21),
            PickerRecoveredSource("/storage/emulated/0/Pictures", true, null, 22)))

    @Test fun displayPreferencesRoundTripAndCorruptionFallback() {
        val value = PickerDisplayPreferences("Modified", true, true, "Folders")
        check(PickerDisplayPreferences.decode(value.encode()) == value)
        for (bad in listOf(null, "", "2|Modified|true|true|Folders", "1|Unknown|true|true|Files",
            "1|Name|TRUE|true|All", "1|Name|true|false|Unknown", "x".repeat(129))) {
            check(PickerDisplayPreferences.decode(bad) == PickerDisplayPreferences())
        }
    }
    @Test fun roundTripPreservesOrderKindAndObservations() {
        val encoded = PickerRecoveryCodec.encode(record)
        check(PickerRecoveryCodec.decode(encoded, now) == record)
        check(!encoded.contains("draft\n"))
        check(PickerRecoveryCodec.draftKey("draft") == PickerRecoveryCodec.draftKey("draft"))
        check(PickerRecoveryCodec.draftKey("draft") != PickerRecoveryCodec.draftKey("another"))
    }
    @Test fun preferenceEnvelopeSurvivesXmlIndentationAndPreservesLegacyReads() {
        val raw = PickerRecoveryCodec.encode(record)
        val stored = PickerRecoveryCodec.encodeStored(record)
        check(stored.startsWith("2:") && stored.none { it.isWhitespace() })
        check(PickerRecoveryCodec.decodeStored(stored, now) == record)
        check(PickerRecoveryCodec.decodeStored(raw, now) == record)
        check(PickerRecoveryCodec.decode(raw + "    ", now) == null)
        check(PickerRecoveryCodec.decodeStored(raw + "    ", now) == record)
        for (bad in listOf(raw + " ", raw + "\t", raw + "    \n", raw + "     ", stored + " ",
            stored + "=", "2:", "3:" + stored.drop(2), "2:/w==", "2:" + "A".repeat(PickerRecoveryCodec.MAX_STORED_CHARS))) {
            check(PickerRecoveryCodec.decodeStored(bad, now) == null)
        }
        check(PickerRecoveryCodec.decodeStored(stored, now - 1) == null)
        check(PickerRecoveryCodec.decodeStored(stored, now + PickerRecoveryCodec.MAX_AGE_MS + 1) == null)
        check(PickerRecoveryCodec.encodeStored(PickerRecoveryCodec.decodeStored(raw + "    ", now)!!) == stored)
    }
    @Test fun expiresAndRejectsClockRollback() {
        val encoded = PickerRecoveryCodec.encode(record)
        check(PickerRecoveryCodec.decode(encoded, now + PickerRecoveryCodec.MAX_AGE_MS) == record)
        check(PickerRecoveryCodec.decode(encoded, now + PickerRecoveryCodec.MAX_AGE_MS + 1) == null)
        check(PickerRecoveryCodec.decode(encoded, now - 1) == null)
    }
    @Test fun malformedRecordsFailClosed() {
        val encoded = PickerRecoveryCodec.encode(record)
        for (bad in listOf(null, "", encoded.dropLast(1), encoded.replaceFirst("1\n", "2\n"),
            encoded.replace("F\t17", "X\t17"), encoded.replace("F\t17", "F\t-2"),
            encoded.replace("F\t17", "F\t999999999999999999999"), encoded + "extra\n", "x".repeat(PickerRecoveryCodec.MAX_CHARS + 1))) {
            check(PickerRecoveryCodec.decode(bad, now) == null)
        }
    }
    @Test fun traversalUrisControlsAndNoncanonicalPathsAreRejected() {
        for (path in listOf("/", "relative", "content://provider/x", "rclone://drive/a", "/a/../b", "/a/./b", "/a//b",
            "/a/b/", "/a/\tb", "/a/\nb", "/a\\b", "/a/" + "b".repeat(4096))) {
            check(!PickerRecoveryCodec.pathShape(path))
            check(runCatching { PickerRecoveryCodec.encode(record.copy(entries = listOf(record.entries.first().copy(path = path)))) }.isFailure)
        }
    }
    @Test fun overlappingAliasPathsAndOversizedBasketsRejected() {
        val a = PickerRecoveredSource("/sdcard/DCIM", true, null, 10)
        val b = PickerRecoveredSource("/storage/emulated/0/DCIM/photo", false, 1, 10)
        check(runCatching { PickerRecoveryCodec.encode(record.copy(entries = listOf(a, b))) }.isFailure)
        check(runCatching { PickerRecoveryCodec.encode(record.copy(entries = emptyList())) }.isFailure)
        check(runCatching { PickerRecoveryCodec.encode(record.copy(entries = List(129) { a.copy(path = "/sdcard/a$it") })) }.isFailure)
        check(runCatching { PickerRecoveryCodec.encode(record.copy(entries = List(128) { a.copy(path = "/sdcard/$it/" + "x".repeat(2000)) })) }.isFailure)
    }
    @Test fun ownershipTransferCannotReplaceNewerOrDeletedSession() {
        check(PickerRecoveryCodec.canSave(null, "new", "new"))
        check(PickerRecoveryCodec.canSave("old", "new", "old"))
        check(PickerRecoveryCodec.canSave("new", "new", "new"))
        check(!PickerRecoveryCodec.canSave("other", "new", "old"))
        check(!PickerRecoveryCodec.canSave(null, "new", "old"))
        check(!PickerRecoveryCodec.canSave("other", "new", null))
    }
}
