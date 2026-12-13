package com.mikeyphw.bkx.android.core.remotes

import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import com.mikeyphw.bkx.android.core.files.StorageCapabilityDiscovery
import com.mikeyphw.bkx.android.core.files.StorageCapabilityReport

const val BKX_GOOGLE_DRIVE_REMOTE_NAME = "bkx-google-drive"
const val BKX_GOOGLE_DRIVE_ROOT_URI = "rclone://$BKX_GOOGLE_DRIVE_REMOTE_NAME/BKX"

data class RcloneRemoteProfile(
    val name: String,
    val type: String,
    val managedByBkx: Boolean = name == BKX_GOOGLE_DRIVE_REMOTE_NAME,
) {
    val rootUri: String get() = "rclone://$name/"
    val storageEndpoint: StorageEndpoint.Rclone? get() = runCatching { StorageEndpoint.Rclone(rootUri) }.getOrNull()
    fun capabilities(runtimeAvailable: Boolean?, configAvailable: Boolean?): StorageCapabilityReport? =
        storageEndpoint?.let { StorageCapabilityDiscovery.rclone(it, runtimeAvailable, configAvailable) }
}

data class RcloneConfigSnapshot(
    val configured: Boolean,
    val profiles: List<RcloneRemoteProfile>,
    val ignoredRemoteNames: List<String> = emptyList(),
)
