package com.mikeyphw.bkx.android.core.files

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Versioned opt-in listing metadata, not a permission or a storage identity grant. */
@Serializable
data class StructuredDirectoryPage(
    val version: Int,
    @SerialName("requested_path") val requestedPath: String,
    @SerialName("resolved_path") val resolvedPath: String,
    val route: String,
    @SerialName("snapshot_id") val snapshotId: String,
    @SerialName("mount_identity") val mountIdentity: String,
    @SerialName("show_hidden") val showHidden: Boolean,
    @SerialName("requested_limit") val requestedLimit: Int,
    @SerialName("effective_limit") val effectiveLimit: Int,
    val offset: Int,
    val returned: Int,
    val total: Int,
    @SerialName("has_more") val hasMore: Boolean,
    val projection: String = "",
)
