package com.mikeyphw.bkx.android.feature.home

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.mikeyphw.bkx.android.R
import com.mikeyphw.bkx.android.core.files.StorageCapability
import com.mikeyphw.bkx.android.core.files.CapabilityState
import com.mikeyphw.bkx.android.core.files.StorageEndpoint
import java.util.Locale

/** Android presentation translation only. Policy values and persisted identities remain unchanged. */
@Composable
internal fun storageText(): StorageText {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    return StorageText(context, configuration.locales[0] ?: Locale.getDefault())
}

internal class StorageText(private val context: Context, locale: Locale) {
    fun get(id: Int, vararg args: Any): String = if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    private val formatting = StorageLocalizedFormatting(locale)
    fun number(value: Number): String = formatting.number(value)
    fun quantity(id: Int, count: Int): String = context.resources.getQuantityString(id, count, number(count))
    fun time(value: Long): String = formatting.time(value)
    fun bytes(value: Long): String = formatting.bytes(value)
    fun exactBytes(value: Long): String = get(R.string.bkx_picker_fmt_raw_bytes, number(value))
    fun fixed(value: String): String = fixedIds[value]?.let { get(it) } ?: value
    fun error(value: String): String {
        if (value == "This older engine exceeded the bounded directory text budget. Update the engine to browse this folder.")
            return get(R.string.bkx_picker_legacy_text_limit)
        fixedIds[value]?.let { return get(it) }
        val limit = Regex("^Choose no more than ([0-9]+) additional sources\\.$").matchEntire(value)
        if (limit != null) limit.groupValues[1].toIntOrNull()?.let {
            return get(R.string.bkx_picker_fmt_source_limit, number(it))
        }
        val prefix = "Could not verify "
        val suffix = ". Remove it or select it again."
        if (value.startsWith(prefix) && value.endsWith(suffix) && value.length > prefix.length + suffix.length)
            return get(R.string.bkx_picker_fmt_verify_failed, value.removePrefix(prefix).removeSuffix(suffix))
        val changedSuffix = " changed. Remove it and select it again."
        if (value.endsWith(changedSuffix) && value.length > changedSuffix.length)
            return get(R.string.bkx_picker_fmt_source_changed, value.removeSuffix(changedSuffix))
        return value // Raw transport/OS diagnostics are not guessed or rewritten.
    }
    fun accessSummary(access: StorageAccessPresentation): String = get(R.string.bkx_picker_fmt_route_status, fixed(access.route), fixed(access.status.label))
    fun accessDetail(access: StorageAccessPresentation): String = access.detailParts.joinToString(" ", transform = ::fixed)
    fun accessLines(access: StorageAccessPresentation): String = accessSummary(access) + "\n" + accessDetail(access)
    fun directorySummary(view: StorageDirectoryView): String = if (view.legacyWindowed) get(
        R.string.bkx_picker_fmt_legacy_window, number(view.entries.size),
        number(if (view.windowEnd > view.windowStart) view.windowStart + 1 else view.windowStart),
        number(view.windowEnd), number(view.loadedCount)) else if (view.indexed) get(
        R.string.bkx_picker_fmt_indexed_window, number(view.entries.size),
        number(if (view.windowEnd > view.windowStart) view.windowStart + 1 else view.windowStart),
        number(view.windowEnd), number(view.loadedCount)) else get(
        if (view.more) R.string.bkx_picker_fmt_page_partial else R.string.bkx_picker_fmt_page_complete,
        number(view.entries.size), number(view.loadedCount))
    fun advancedSummary(filter: StorageAdvancedFilter): List<String> = buildList {
        if (filter.extensions.isNotBlank()) add(get(R.string.bkx_picker_fmt_extensions, filter.extensions))
        if (filter.size != StorageSizeFilter.Any) add(fixed(filter.size.label))
        if (filter.age != StorageAgeFilter.Any) add(fixed(filter.age.label))
    }
    fun capability(value: StorageCapability): String = fixed(when (value) {
        StorageCapability.Read -> "Read"
        StorageCapability.List -> "List directory"
        StorageCapability.Metadata -> "Metadata"
        StorageCapability.Write -> "Write"
        StorageCapability.Seek -> "Seek"
        StorageCapability.Rename -> "Rename"
        StorageCapability.Delete -> "Delete"
        StorageCapability.FreeSpace -> "Free space"
        StorageCapability.PreserveMetadata -> "Preserve metadata"
        StorageCapability.AtomicPublication -> "Atomic publication"
        StorageCapability.FileSizeLimit -> "File size limit"
    })
    fun capabilityState(value: CapabilityState): String = fixed(value.name)
    fun crumbLabel(crumb: StorageBreadcrumb): String = if (crumb.internalRoot) fixed("Internal storage")
        else crumb.catalogEndpoint?.let { catalogLabel(crumb.label, it, crumb.path, crumb.rootFallbackLabel) } ?: crumb.label
    fun locationLabel(item: StorageLocationItem): String = catalogLabel(item.label, item.choice.endpoint, item.choice.path, item.rootFallbackLabel)
    private fun catalogLabel(label: String, endpoint: StorageEndpoint, path: String, rootFallbackLabel: Boolean): String {
        // Only decorate catalog-generated labels. Never translate a user's volume or remote name.
        val delimiter = " · "
        val fallbackSuffix = " · root fallback if needed"
        val hasFallback = rootFallbackLabel && label.endsWith(fallbackSuffix) && endpoint !is StorageEndpoint.Rclone &&
            endpoint !is StorageEndpoint.SafTree && endpoint !is StorageEndpoint.SafDocument
        val base = if (hasFallback) label.removeSuffix(fallbackSuffix) else label
        val localized = when (endpoint) {
            is StorageEndpoint.SafTree, is StorageEndpoint.SafDocument -> {
                val kind = if (endpoint is StorageEndpoint.SafTree) "Granted provider folder" else "Granted provider document"
                if (base == kind || base.startsWith(kind + delimiter)) fixed(kind) + base.removePrefix(kind) else base
            }
            is StorageEndpoint.RemovableVolume -> {
                val prefix = if (endpoint.privileged) "Privileged mounted storage" else "USB / SD"
                val status = base.substringAfterLast(delimiter)
                if (base.startsWith(prefix + delimiter) && status in setOf("mounted", "read-only", "unavailable", "disconnected"))
                    fixed(prefix) + base.removePrefix(prefix).removeSuffix(status) + fixed(status) else base
            }
            is StorageEndpoint.NativePath -> if (path in setOf("/storage/emulated/0", "/sdcard", "/storage/self/primary") && base == "Internal storage") fixed(base) else base
            is StorageEndpoint.PrivilegedPath -> if (base in setOf("Termux files", "Termux home", "Termux storage links", "Termux prefix", "Root modules and state", "Application private data")) fixed(base) else base
            else -> base
        }
        return if (hasFallback) localized + delimiter + fixed("root fallback if needed") else localized
    }
    fun locationDetails(item: StorageLocationItem): String {
        if (item.access == null) return item.details.joinToString("\n")
        return buildList {
            if (item.provider == null) add(item.choice.path)
            add(accessSummary(item.access))
            item.choice.unavailableReason?.let { add(fixed(it)) }
            item.freeBytes?.let { add(get(R.string.bkx_picker_fmt_free_space, bytes(it))) }
            if (item.fileLimitRelevant) add(item.maxFileBytes?.let { get(R.string.bkx_picker_fmt_max_file_catalog, exactBytes(it)) }
                ?: fixed("File size limit unknown"))
        }.joinToString("\n")
    }
    private companion object {
        val fixedIds = mapOf(
            "Read" to R.string.bkx_picker_read_9b9a8d0,
            "List directory" to R.string.bkx_picker_list_directory_930a815,
            "Metadata" to R.string.bkx_picker_metadata_9eddf57,
            "Write" to R.string.bkx_picker_write_3f00927,
            "Seek" to R.string.bkx_picker_seek_67ae340,
            "Rename" to R.string.bkx_picker_rename_3064d79,
            "Delete" to R.string.bkx_picker_delete_e2d0a54,
            "Free space" to R.string.bkx_picker_free_space_64cd989,
            "Preserve metadata" to R.string.bkx_picker_preserve_metadata_9d577b8,
            "Atomic publication" to R.string.bkx_picker_atomic_publication_c0323c0,
            "File size limit" to R.string.bkx_picker_file_size_limit_948b0ec,
            "Available" to R.string.bkx_picker_available_e674447,
            "Unavailable" to R.string.bkx_picker_unavailable_ca18449,
            "Unknown" to R.string.bkx_picker_unknown_b764cdc,
            "Expanded" to R.string.bkx_picker_expanded_e72d5d8,
            "Collapsed" to R.string.bkx_picker_collapsed_b322b65,
            "Termux files" to R.string.bkx_picker_termux_files_3e63d54,
            "Termux home" to R.string.bkx_picker_termux_home_32f6822,
            "Termux storage links" to R.string.bkx_picker_termux_storage_links_c424f6b,
            "Termux prefix" to R.string.bkx_picker_termux_prefix_149e364,
            "Root modules and state" to R.string.bkx_picker_root_modules_and_state_a61e3ea,
            "Application private data" to R.string.bkx_picker_application_private_data_8458cf6,
            "Storage volume" to R.string.bkx_picker_storage_volume_12e20d1,
            "root fallback if needed" to R.string.bkx_picker_root_fallback_if_needed_f59410d,
            "Granted provider folder" to R.string.bkx_picker_granted_provider_folder_f77dd89,
            "Granted provider document" to R.string.bkx_picker_granted_provider_document_bf7e343,
            "Privileged mounted storage" to R.string.bkx_picker_privileged_mounted_storage_5c7f748,
            "mounted" to R.string.bkx_picker_mounted_6704cfb,
            "read-only" to R.string.bkx_picker_read_only_4fed397,
            "unavailable" to R.string.bkx_picker_unavailable_ba691ba,
            "disconnected" to R.string.bkx_picker_disconnected_d0cb8d2,
            "Not independently observed for this endpoint." to R.string.bkx_picker_not_independently_observed_for_this_endpoint_2aac0ad,
            "Required filesystem access route is unavailable." to R.string.bkx_picker_required_filesystem_access_route_is_unavailable_622cdcb,
            "Volume is not mounted." to R.string.bkx_picker_volume_is_not_mounted_2dabdbe,
            "Location is not visible to the current route." to R.string.bkx_picker_location_is_not_visible_to_the_current_route_68e58fb,
            "Filesystem metadata observed by the selected route." to R.string.bkx_picker_filesystem_metadata_observed_by_the_selected_rou_8da4790,
            "Filesystem read-permission probe failed." to R.string.bkx_picker_filesystem_read_permission_probe_failed_78f6dc6,
            "Location is not a directory." to R.string.bkx_picker_location_is_not_a_directory_4d23517,
            "Volume is mounted read-only." to R.string.bkx_picker_volume_is_mounted_read_only_a53ad26,
            "Filesystem write-permission probe failed." to R.string.bkx_picker_filesystem_write_permission_probe_failed_c459639,
            "Filesystem capacity was observed." to R.string.bkx_picker_filesystem_capacity_was_observed_10f9f58,
            "A filesystem file-size ceiling was observed; quotas and write permissions still apply." to R.string.bkx_picker_a_filesystem_file_size_ceiling_was_observed_quot_b90c4f2,
            "Independent POSIX permissions are not supported by this filesystem." to R.string.bkx_picker_independent_posix_permissions_are_not_supported_ea562d6,
            "A provider destination requires a tree and current read/write grants." to R.string.bkx_picker_a_provider_destination_requires_a_tree_and_curre_6f7da5a,
            "Provider creation and write access must be verified during publication." to R.string.bkx_picker_provider_creation_and_write_access_must_be_verif_308a4b5,
            "Provider rename support must be observed on a newly created folder." to R.string.bkx_picker_provider_rename_support_must_be_observed_on_a_ne_1a5d3fe,
            "Provider cleanup support must be observed on the transaction folder." to R.string.bkx_picker_provider_cleanup_support_must_be_observed_on_the_ec66038,
            "DocumentsProvider does not guarantee atomic rename semantics." to R.string.bkx_picker_documentsprovider_does_not_guarantee_atomic_rena_b356cbc,
            "No current provider read grant." to R.string.bkx_picker_no_current_provider_read_grant_a1c508c,
            "Content was read by the provider staging route." to R.string.bkx_picker_content_was_read_by_the_provider_staging_route_c2b7db6,
            "Provider tree traversal completed during staging." to R.string.bkx_picker_provider_tree_traversal_completed_during_staging_a500919,
            "A document is not a tree." to R.string.bkx_picker_a_document_is_not_a_tree_61ff41e,
            "Rclone runtime is unavailable." to R.string.bkx_picker_rclone_runtime_is_unavailable_401a693,
            "Rclone configuration is unavailable." to R.string.bkx_picker_rclone_configuration_is_unavailable_1a485c7,
            "Requires a fresh operator-approved Skybind R1 request." to R.string.bkx_picker_requires_a_fresh_operator_approved_skybind_r1_re_65b9a9f,
            "Skybind R1 exposes read-only metadata, not this operation." to R.string.bkx_picker_skybind_r1_exposes_read_only_metadata_not_this_o_503f036,
            "Current directory listing completed." to R.string.bkx_picker_current_directory_listing_completed_9965987,
            "This location is not supported by the current selection." to R.string.bkx_picker_this_location_is_not_supported_by_the_current_se_df10d28,
            "Choose a folder below the managed Drive root." to R.string.bkx_picker_choose_a_folder_below_the_managed_drive_root_6a1869c,
            "The repository child path is not supported." to R.string.bkx_picker_the_repository_child_path_is_not_supported_e4ef1bd,
            "Choose a currently discovered storage volume." to R.string.bkx_picker_choose_a_currently_discovered_storage_volume_a44176b,
            "Choose a currently discovered privileged mount." to R.string.bkx_picker_choose_a_currently_discovered_privileged_mount_d1644b2,
            "Choose either a folder or its contents, not both." to R.string.bkx_picker_choose_either_a_folder_or_its_contents_not_both_51fbdd5,
            "Not enough remaining source slots. Narrow the visible results or remove selections." to R.string.bkx_picker_not_enough_remaining_source_slots_narrow_the_vis_c0fc6ce,
            "Selection is no longer current. Reopen the folder and review the basket." to R.string.bkx_picker_selection_is_no_longer_current_reopen_the_folder_1832ff2,
            "Remove the incompatible source before adding files." to R.string.bkx_picker_remove_the_incompatible_source_before_adding_fil_03ec1bb,
            "A selected source is unavailable, unsupported or overlaps an existing source. Review the basket." to R.string.bkx_picker_a_selected_source_is_unavailable_unsupported_or_3f4a866,
            "A selected source changed or could not be verified. Remove it and select it again." to R.string.bkx_picker_a_selected_source_changed_or_could_not_be_verifi_080a22e,
            "Selection is no longer current. Select the files again." to R.string.bkx_picker_selection_is_no_longer_current_select_the_files_41212b3,
            "A selected file is no longer available or was already added." to R.string.bkx_picker_a_selected_file_is_no_longer_available_or_was_al_7875563,
            "Invalid source selection." to R.string.bkx_picker_invalid_source_selection_2d2f30f,
            "Unable to verify the selected sources." to R.string.bkx_picker_unable_to_verify_the_selected_sources_dd86f6e,
            "Saved location was removed." to R.string.bkx_picker_saved_location_was_removed_9eaebaf,
            "Location is not supported by this picker." to R.string.bkx_picker_location_is_not_supported_by_this_picker_1a87138,
            "Choose the exact saved location. To change its identity, replace the favorite explicitly." to R.string.bkx_picker_choose_the_exact_saved_location_to_change_its_id_0fc0581,
            "Android did not grant the required persistent access." to R.string.bkx_picker_android_did_not_grant_the_required_persistent_ac_7e80a62,
            "Favorite changed or was removed." to R.string.bkx_picker_favorite_changed_or_was_removed_04b2e1e,
            "Choose a different location, or reauthorize the existing reference." to R.string.bkx_picker_choose_a_different_location_or_reauthorize_the_e_3bebd93,
            "Android all-files access is not granted for direct filesystem browsing." to R.string.bkx_picker_android_all_files_access_is_not_granted_for_dire_d3d806a,
            "100 MiB or more" to R.string.bkx_picker_100_mib_or_more_422fc8d,
            "1–100 MiB" to R.string.bkx_picker_1_100_mib_409a8dd,
            "Access is checked when opened; the route is not a permission grant." to R.string.bkx_picker_access_is_checked_when_opened_the_route_is_not_a_fcd2046,
            "Access not yet verified" to R.string.bkx_picker_access_not_yet_verified_6df38e8,
            "Access unavailable" to R.string.bkx_picker_access_unavailable_58b1510,
            "Add current folder to favorites" to R.string.bkx_picker_add_current_folder_to_favorites_7d7e21c,
            "Add file" to R.string.bkx_picker_add_file_2c83c00,
            "Add this folder" to R.string.bkx_picker_add_this_folder_d73e78e,
            "Advanced · privileged storage" to R.string.bkx_picker_advanced_privileged_storage_6980b54,
            "All entries" to R.string.bkx_picker_all_entries_75a00fa,
            "Android provider" to R.string.bkx_picker_android_provider_d375cbf,
            "Android provider · saved reference" to R.string.bkx_picker_android_provider_saved_reference_8d624b3,
            "Android provider · staged publication" to R.string.bkx_picker_android_provider_staged_publication_4f9fb08,
            "Android provider · staged read" to R.string.bkx_picker_android_provider_staged_read_31f8a12,
            "Android provider · streaming or staging" to R.string.bkx_picker_android_provider_streaming_or_staging_11d93fe,
            "Any modification date" to R.string.bkx_picker_any_modification_date_1813ac0,
            "Any size" to R.string.bkx_picker_any_size_9f46b4f,
            "Availability not verified" to R.string.bkx_picker_availability_not_verified_1fcf50b,
            "Available to check; access is not yet verified" to R.string.bkx_picker_available_to_check_access_is_not_yet_verified_9002961,
            "Back" to R.string.bkx_picker_back_76900f1,
            "Below 1 MiB" to R.string.bkx_picker_below_1_mib_4a5a275,
            "Browse" to R.string.bkx_picker_browse_3227aa9,
            "Browsing does not establish write access. Choose a writable destination." to R.string.bkx_picker_browsing_does_not_establish_write_access_choose_e3a7910,
            "Change the search or filter to see other entries in this folder." to R.string.bkx_picker_change_the_search_or_filter_to_see_other_entries_a951b3f,
            "Check access or browse to a replacement folder." to R.string.bkx_picker_check_access_or_browse_to_a_replacement_folder_f1587f7,
            "Check current storage observations before using this location." to R.string.bkx_picker_check_current_storage_observations_before_using_7e02e26,
            "Check root availability, then check again." to R.string.bkx_picker_check_root_availability_then_check_again_6c7d9b8,
            "Check the remote configuration and runtime, then check again." to R.string.bkx_picker_check_the_remote_configuration_and_runtime_then_4c4e618,
            "Checking access" to R.string.bkx_picker_checking_access_0faade3,
            "Checking storage identity" to R.string.bkx_picker_checking_storage_identity_3a57908,
            "Choose a current storage location before browsing." to R.string.bkx_picker_choose_a_current_storage_location_before_browsin_99315b8,
            "Choose a folder instead" to R.string.bkx_picker_choose_a_folder_instead_8619082,
            "Choose a storage location" to R.string.bkx_picker_choose_a_storage_location_b969eca,
            "Choose archive" to R.string.bkx_picker_choose_archive_4fe8382,
            "Choose archive destination" to R.string.bkx_picker_choose_archive_destination_fdda4a0,
            "Choose backup destination" to R.string.bkx_picker_choose_backup_destination_ccce28c,
            "Choose backup source" to R.string.bkx_picker_choose_backup_source_8f4bf22,
            "Choose chroot archive" to R.string.bkx_picker_choose_chroot_archive_edb4830,
            "Choose file" to R.string.bkx_picker_choose_file_b09c73d,
            "Choose repository folder" to R.string.bkx_picker_choose_repository_folder_47725e6,
            "Choose restore destination" to R.string.bkx_picker_choose_restore_destination_c85bac3,
            "Choose saved archive destination" to R.string.bkx_picker_choose_saved_archive_destination_e880e28,
            "Choose saved job destination" to R.string.bkx_picker_choose_saved_job_destination_6633d37,
            "Choose saved job source" to R.string.bkx_picker_choose_saved_job_source_b966731,
            "Choose saved sync source folder" to R.string.bkx_picker_choose_saved_sync_source_folder_3840a30,
            "Choose saved transfer source" to R.string.bkx_picker_choose_saved_transfer_source_5c983d8,
            "Choose the volume again to check its current identity and access." to R.string.bkx_picker_choose_the_volume_again_to_check_its_current_ide_b391686,
            "Choose transfer destination" to R.string.bkx_picker_choose_transfer_destination_8d87936,
            "Choose transfer source" to R.string.bkx_picker_choose_transfer_source_4ac99e1,
            "Choose transfer source folder" to R.string.bkx_picker_choose_transfer_source_folder_2fd3e20,
            "Clear" to R.string.bkx_picker_clear_83b12c2,
            "Content is copied into controlled local staging." to R.string.bkx_picker_content_is_copied_into_controlled_local_staging_e97d24e,
            "Could not open location" to R.string.bkx_picker_could_not_open_location_7412d07,
            "Current" to R.string.bkx_picker_current_e0d1b68,
            "Device filesystem" to R.string.bkx_picker_device_filesystem_8bb70e5,
            "Device storage · USB / SD" to R.string.bkx_picker_device_storage_usb_sd_69ab4e5,
            "Diagnostics" to R.string.bkx_picker_diagnostics_268f14b,
            "Eligible documents may stream directly; otherwise BKX stages a local copy. The route is decided after selection." to R.string.bkx_picker_eligible_documents_may_stream_directly_otherwise_ec43966,
            "Empty files" to R.string.bkx_picker_empty_files_426d2e5,
            "Favorite" to R.string.bkx_picker_favorite_ea713ec,
            "Favorites" to R.string.bkx_picker_favorites_7a1f2a8,
            "File" to R.string.bkx_picker_file_50009ce,
            "File app" to R.string.bkx_picker_file_app_0fead96,
            "File size" to R.string.bkx_picker_file_size_ff04429,
            "File size limit unknown" to R.string.bkx_picker_file_size_limit_unknown_cb6ce1f,
            "Files" to R.string.bkx_picker_files_abc7e98,
            "Folder" to R.string.bkx_picker_folder_74ccd43,
            "Folder contents are copied into controlled local staging." to R.string.bkx_picker_folder_contents_are_copied_into_controlled_local_8008f07,
            "Folder listed" to R.string.bkx_picker_folder_listed_59dc320,
            "Folder not loaded" to R.string.bkx_picker_folder_not_loaded_ac1fc5d,
            "Folders" to R.string.bkx_picker_folders_c4d6bb2,
            "Granted Android locations" to R.string.bkx_picker_granted_android_locations_1bf8078,
            "Grid" to R.string.bkx_picker_grid_0d7d12a,
            "Import files" to R.string.bkx_picker_import_files_824ca25,
            "Internal storage" to R.string.bkx_picker_internal_storage_8701c29,
            "Large grid" to R.string.bkx_picker_large_grid_f901461,
            "Layout" to R.string.bkx_picker_layout_a511909,
            "Links cannot be selected" to R.string.bkx_picker_links_cannot_be_selected_9bc1194,
            "List" to R.string.bkx_picker_list_6f202f5,
            "Listing not current" to R.string.bkx_picker_listing_not_current_b386623,
            "Load more entries" to R.string.bkx_picker_load_more_entries_2c1c660,
            "Loading more entries" to R.string.bkx_picker_loading_more_entries_9793530,
            "Local storage is not currently accessible; refresh or reselect" to R.string.bkx_picker_local_storage_is_not_currently_accessible_refres_dec4170,
            "Location unavailable" to R.string.bkx_picker_location_unavailable_e601be7,
            "Locations" to R.string.bkx_picker_locations_95c6117,
            "Modified" to R.string.bkx_picker_modified_e8ce5dc,
            "Modified date" to R.string.bkx_picker_modified_date_5b20101,
            "Name" to R.string.bkx_picker_name_dcd1d52,
            "No entries to show" to R.string.bkx_picker_no_entries_to_show_fee7d53,
            "No matching entries" to R.string.bkx_picker_no_matching_entries_9c940e9,
            "No matching loaded entries" to R.string.bkx_picker_no_matching_loaded_entries_b6ea84e,
            "No unambiguous retained grant observation. Access must be checked." to R.string.bkx_picker_no_unambiguous_retained_grant_observation_access_be0649f,
            "Not selectable for this operation" to R.string.bkx_picker_not_selectable_for_this_operation_a74726f,
            "Not supported by this operation; choose another location" to R.string.bkx_picker_not_supported_by_this_operation_choose_another_l_9d8e8b7,
            "On this device" to R.string.bkx_picker_on_this_device_38b9d88,
            "Open a location before browsing files." to R.string.bkx_picker_open_a_location_before_browsing_files_60e49d3,
            "Open the folder to obtain a current listing." to R.string.bkx_picker_open_the_folder_to_obtain_a_current_listing_2ded49e,
            "Open with another app" to R.string.bkx_picker_open_with_another_app_18ddb50,
            "Opening folder" to R.string.bkx_picker_opening_folder_2c4e6cd,
            "Original order" to R.string.bkx_picker_original_order_9875877,
            "Other entries" to R.string.bkx_picker_other_entries_333f10e,
            "Past 24 hours" to R.string.bkx_picker_past_24_hours_324f17e,
            "Past 30 days" to R.string.bkx_picker_past_30_days_ea8721e,
            "Past 7 days" to R.string.bkx_picker_past_7_days_8a28e5f,
            "Path" to R.string.bkx_picker_path_62fa5a5,
            "Permission was observed, not successful provider access." to R.string.bkx_picker_permission_was_observed_not_successful_provider_b17c812,
            "Persistent access possible" to R.string.bkx_picker_persistent_access_possible_7f2cdb6,
            "Persistent access required" to R.string.bkx_picker_persistent_access_required_5b7311b,
            "Pick the file or folder again with the required permission." to R.string.bkx_picker_pick_the_file_or_folder_again_with_the_required_3ae6518,
            "Privileged access is checked when used; a listing does not prove write access." to R.string.bkx_picker_privileged_access_is_checked_when_used_a_listing_fc245e5,
            "Privileged filesystem" to R.string.bkx_picker_privileged_filesystem_da3d5ee,
            "Privileged route unavailable; check root settings" to R.string.bkx_picker_privileged_route_unavailable_check_root_settings_a0a2a3e,
            "Provider permission missing; use the Android picker again" to R.string.bkx_picker_provider_permission_missing_use_the_android_pick_ca72013,
            "Reading directory entries…" to R.string.bkx_picker_reading_directory_entries_bc13db7,
            "Reauthorize the same Android location, or explicitly choose a replacement." to R.string.bkx_picker_reauthorize_the_same_android_location_or_explici_9b3634d,
            "Recent" to R.string.bkx_picker_recent_690dbe9,
            "Recent locations" to R.string.bkx_picker_recent_locations_9a0e60a,
            "Reconnect the original volume and check again. A different device at the old mount path is not a match." to R.string.bkx_picker_reconnect_the_original_volume_and_check_again_a_ec9b796,
            "Refresh locations" to R.string.bkx_picker_refresh_locations_c7c3a98,
            "Refresh storage observations" to R.string.bkx_picker_refresh_storage_observations_d9f24bc,
            "Refreshing storage locations" to R.string.bkx_picker_refreshing_storage_locations_e92653b,
            "Remote locations" to R.string.bkx_picker_remote_locations_669bb66,
            "Remote metadata only" to R.string.bkx_picker_remote_metadata_only_d02c644,
            "Remote not configured or runtime unavailable" to R.string.bkx_picker_remote_not_configured_or_runtime_unavailable_b8cbf43,
            "Remote storage · Rclone" to R.string.bkx_picker_remote_storage_rclone_949e9b7,
            "Removable storage" to R.string.bkx_picker_removable_storage_3de9058,
            "Remove" to R.string.bkx_picker_remove_c3812fc,
            "Remove current folder from favorites" to R.string.bkx_picker_remove_current_folder_from_favorites_432876b,
            "Reopen a currently discovered volume." to R.string.bkx_picker_reopen_a_currently_discovered_volume_679c4f8,
            "Reopen or refresh the location before selecting it." to R.string.bkx_picker_reopen_or_refresh_the_location_before_selecting_4dc533c,
            "Reopen storage location" to R.string.bkx_picker_reopen_storage_location_30afd6f,
            "Required permission is absent from current observations. Pick the file or folder again." to R.string.bkx_picker_required_permission_is_absent_from_current_obser_d603727,
            "Required permission not observed" to R.string.bkx_picker_required_permission_not_observed_e08d679,
            "Requires retained read permission." to R.string.bkx_picker_requires_retained_read_permission_c7b9712,
            "Requires retained read/write folder permission." to R.string.bkx_picker_requires_retained_read_write_folder_permission_46e3bfc,
            "Restore write access or choose another destination." to R.string.bkx_picker_restore_write_access_or_choose_another_destinati_e98e0d1,
            "Results are incomplete. Load more entries or resume loading the whole folder." to R.string.bkx_picker_results_are_incomplete_load_more_entries_or_resu_9768320,
            "Retained read permission observed" to R.string.bkx_picker_retained_read_permission_observed_450b0e0,
            "Retained read/write permission observed" to R.string.bkx_picker_retained_read_write_permission_observed_3ed6280,
            "Retains a folder reference; the archive is staged and published when the job runs. Provider writes are checked at publication." to R.string.bkx_picker_retains_a_folder_reference_the_archive_is_staged_2a88b23,
            "Retains a provider reference for a saved job; access is rechecked when it runs." to R.string.bkx_picker_retains_a_provider_reference_for_a_saved_job_acc_c8602cb,
            "Reusable only if Android grants and BKX retains permission." to R.string.bkx_picker_reusable_only_if_android_grants_and_bkx_retains_9e93e1f,
            "Root access required" to R.string.bkx_picker_root_access_required_a2bcfd4,
            "Root fallback may be used if configured." to R.string.bkx_picker_root_fallback_may_be_used_if_configured_fbe3e6e,
            "Select file" to R.string.bkx_picker_select_file_5928602,
            "Select files" to R.string.bkx_picker_select_files_e04221c,
            "Select folder" to R.string.bkx_picker_select_folder_2ed6bf9,
            "Selection is paused until the updated listing is ready." to R.string.bkx_picker_selection_is_paused_until_the_updated_listing_is_8dda8c2,
            "Show" to R.string.bkx_picker_show_0df6f1c,
            "Size" to R.string.bkx_picker_size_1af8519,
            "Special entry" to R.string.bkx_picker_special_entry_439b136,
            "Special entry cannot be selected" to R.string.bkx_picker_special_entry_cannot_be_selected_f5ea349,
            "Storage diagnostics" to R.string.bkx_picker_storage_diagnostics_fe15775,
            "Storage location not verified" to R.string.bkx_picker_storage_location_not_verified_5e57222,
            "Storage locations" to R.string.bkx_picker_storage_locations_f8e839d,
            "Storage volume unavailable" to R.string.bkx_picker_storage_volume_unavailable_ca95b96,
            "Symbolic link" to R.string.bkx_picker_symbolic_link_20cd41f,
            "Temporary access only" to R.string.bkx_picker_temporary_access_only_9a74452,
            "The archive is staged locally before publication. Provider writes are checked at publication." to R.string.bkx_picker_the_archive_is_staged_locally_before_publication_185d4f9,
            "The volume may be disconnected or inaccessible. Refresh locations, then choose a currently available volume." to R.string.bkx_picker_the_volume_may_be_disconnected_or_inaccessible_r_d0eb472,
            "This action cannot retain a new grant; select again if access expires." to R.string.bkx_picker_this_action_cannot_retain_a_new_grant_select_aga_dd96dd4,
            "This folder was listed. File access and any required writes are checked separately." to R.string.bkx_picker_this_folder_was_listed_file_access_and_any_requi_9d60a33,
            "This listing contains no entries available to the picker." to R.string.bkx_picker_this_listing_contains_no_entries_available_to_th_bc9fc24,
            "This selection is currently unavailable." to R.string.bkx_picker_this_selection_is_currently_unavailable_c1e769a,
            "Try again or choose another storage location." to R.string.bkx_picker_try_again_or_choose_another_storage_location_3dde850,
            "Type" to R.string.bkx_picker_type_baaddf7,
            "Unavailable for this selection" to R.string.bkx_picker_unavailable_for_this_selection_9312ea6,
            "Unreadable entry" to R.string.bkx_picker_unreadable_entry_756cbfe,
            "Use a compatible picker or replace the favorite with an allowed location." to R.string.bkx_picker_use_a_compatible_picker_or_replace_the_favorite_7df6c24,
            "Use as destination" to R.string.bkx_picker_use_as_destination_bef0ecf,
            "Use repository folder" to R.string.bkx_picker_use_repository_folder_99842e3,
            "Use this folder" to R.string.bkx_picker_use_this_folder_30cbaec,
            "Volume absent, ambiguous or unidentified; reinsert or reselect" to R.string.bkx_picker_volume_absent_ambiguous_or_unidentified_reinsert_1b65dd9,
            "Wait for current permission observations." to R.string.bkx_picker_wait_for_current_permission_observations_785d65d,
            "Wait for current storage observations." to R.string.bkx_picker_wait_for_current_storage_observations_16809c8,
            "Wait for current volume identity and access observations." to R.string.bkx_picker_wait_for_current_volume_identity_and_access_obse_4f1fad0,
            "Wait until this volume is verified before selecting files or folders." to R.string.bkx_picker_wait_until_this_volume_is_verified_before_select_9a5d05c,
            "Waiting for current volume observations." to R.string.bkx_picker_waiting_for_current_volume_observations_fd8361d,
            "Write access unavailable" to R.string.bkx_picker_write_access_unavailable_18e9181,
            "Write access unavailable; choose another destination" to R.string.bkx_picker_write_access_unavailable_choose_another_destinat_9393a3c,
        )
    }
}
