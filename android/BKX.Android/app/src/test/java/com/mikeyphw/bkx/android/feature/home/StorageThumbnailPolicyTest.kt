package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import org.junit.Test

class StorageThumbnailPolicyTest {
    private val root = "/storage/emulated/0/Pictures"
    private val image = FilesystemBrowserEntry("$root/photo.JPG", "photo.JPG", FilesystemEntryKind.File, 4096, 1234567)
    private fun state(entry: FilesystemBrowserEntry = image, path: String = root) = FilesystemBrowserUiState(
        open = true, target = FilesystemSelectionTarget.BackupSource, currentPath = path, listedPath = path,
        requestId = "preview-request", entries = listOf(entry), listingRevision = 3)

    @Test fun currentSharedFileHasBoundedIdentity() {
        val expected = StorageThumbnailKey(image.path, 4096, 1234567)
        check(StorageThumbnailPolicy.candidate(image, state()) == expected)
        for (alias in listOf("/sdcard/Pictures", "/storage/self/primary/Pictures")) {
            val aliased = image.copy(path = "$alias/photo.JPG")
            check(StorageThumbnailPolicy.candidate(aliased, state(aliased, alias)) == expected.copy(path = aliased.path))
        }
    }
    @Test fun staleAmbiguousAndUnverifiedListingsNeverPreview() {
        for (bad in listOf(state().copy(open = false), state().copy(loading = true), state().copy(error = "failed"),
            state().copy(listedPath = "/sdcard"), state().copy(requestId = ""), state().copy(volumeVerificationPending = true),
            state().copy(basketVerificationPending = true), state().copy(catalogRefreshing = true),
            state().copy(entries = listOf(image, image)), state().copy(entries = emptyList()),
            state().copy(target = FilesystemSelectionTarget.BackupDestination))) {
            check(StorageThumbnailPolicy.candidate(image, bad) == null)
        }
    }
    @Test fun unsupportedRoutesAndPathsNeverPreview() {
        for (path in listOf("/data/data/app/photo.JPG", "/mnt/media_rw/ABCD/photo.JPG", "/storage/ABCD-1234/photo.JPG",
            "rclone://remote/photo.JPG", "content://provider/photo.JPG", "/sdcard-backup/photo.JPG", "/sdcard/Android/data/app/photo.JPG",
            "/sdcard/Pictures/../photo.JPG", "/sdcard/Pictures//photo.JPG", "$root/sub/photo.JPG")) {
            val entry = image.copy(path = path)
            val parent = if (path == "$root/sub/photo.JPG") root else path.substringBeforeLast('/')
            check(StorageThumbnailPolicy.candidate(entry, state(entry, parent)) == null)
        }
    }
    @Test fun onlyKnownSizeAndTimestampForSupportedRegularFiles() {
        for (entry in listOf(image.copy(kind = FilesystemEntryKind.Symlink), image.copy(kind = FilesystemEntryKind.Directory),
            image.copy(kind = FilesystemEntryKind.Special), image.copy(kind = FilesystemEntryKind.Unreadable),
            image.copy(path = "$root/photo.svg"), image.copy(path = "$root/video.mp4"), image.copy(sizeBytes = null),
            image.copy(sizeBytes = 0), image.copy(sizeBytes = -1), image.copy(sizeBytes = StorageThumbnailPolicy.MAX_INPUT_BYTES + 1),
            image.copy(modifiedAtEpochMillis = null), image.copy(modifiedAtEpochMillis = -1))) {
            check(StorageThumbnailPolicy.candidate(entry, state(entry)) == null)
        }
    }
    @Test fun sampleBoundsRejectUnknownFormatsAndOversizedImages() {
        check(StorageThumbnailPolicy.sampleSize(1, 1, "image/png") == 1)
        check(StorageThumbnailPolicy.sampleSize(256, 256, "image/png") == 1)
        check(StorageThumbnailPolicy.sampleSize(257, 100, "image/jpeg") == 2)
        check(StorageThumbnailPolicy.sampleSize(8192, 4096, "image/webp") == 32)
        check(StorageThumbnailPolicy.sampleSize(8192, 8192, "image/jpeg") == null)
        check(StorageThumbnailPolicy.sampleSize(8193, 10, "image/jpeg") == null)
        check(StorageThumbnailPolicy.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE, "image/jpeg") == null)
        check(StorageThumbnailPolicy.sampleSize(0, 100, "image/jpeg") == null)
        check(StorageThumbnailPolicy.sampleSize(100, -1, "image/jpeg") == null)
        check(StorageThumbnailPolicy.sampleSize(100, 100, null) == null)
        check(StorageThumbnailPolicy.sampleSize(100, 100, "image/gif") == null)
    }
    @Test fun descriptorObservationRequiresKindSizeAndTime() {
        val key = requireNotNull(StorageThumbnailPolicy.candidate(image, state()))
        check(StorageThumbnailPolicy.matchesStat(key, 4096, 1234, true))
        check(!StorageThumbnailPolicy.matchesStat(key, 4095, 1234, true))
        check(!StorageThumbnailPolicy.matchesStat(key, 4096, 1235, true))
        check(!StorageThumbnailPolicy.matchesStat(key, 4096, 1234, false))
    }
    @Test fun layoutAndMetadataDoNotChangeProjectionOrForcePagination() {
        val base = state().copy(nextOffset = 1, listingTotal = 2)
        for (layout in StorageLayout.entries) {
            val options = StorageViewOptions(layout = layout, thumbnails = true, metadata = false)
            check(options.listingOptions() == StorageViewOptions())
            check(!options.requiresCompleteListing)
            check(StorageDirectoryViewPolicy.resolve(base, options).entries === base.entries)
            check(StorageDirectoryViewPolicy.automaticPage(base, options, false) == null)
        }
    }
    @Test fun displayVersionOneMigratesAndVersionTwoValidates() {
        val old = PickerDisplayPreferences.decode("1|Name|true|false|Files")
        check(old == PickerDisplayPreferences("Name", true, false, "Files"))
        val next = old.copy(layout = "LargeGrid", thumbnails = true, metadata = false)
        check(PickerDisplayPreferences.decode(next.encode()) == next)
        for (bad in listOf(next.encode().replace("LargeGrid", "Broken"), next.encode().replace("|true|false", "|TRUE|false"),
            next.encode() + "|extra", next.encode().replaceFirst("2|", "3|"))) {
            check(PickerDisplayPreferences.decode(bad) == PickerDisplayPreferences())
        }
    }
}
