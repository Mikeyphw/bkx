package com.mikeyphw.bkx.android.core.files

/** Advertised Android picker actions, not storage access or proof of a grant. */
enum class ExternalPickerAction(val kind: PickerProviderKind, val transientOnly: Boolean = false) {
    OpenDocument(PickerProviderKind.Document),
    OpenTree(PickerProviderKind.Tree),
    GetContent(PickerProviderKind.Document, transientOnly = true),
}

data class ExternalPickerHandler(
    val packageName: String,
    val activityName: String,
    val label: String,
    val action: ExternalPickerAction,
) {
    init {
        require(packageName.isNotBlank() && activityName.isNotBlank() && label.isNotBlank())
        require(listOf(packageName, activityName, label).none { value -> value.any { it.isISOControl() } })
    }
    val displayName: String get() = when (packageName) {
        "com.mixplorer" -> "MiXplorer"
        "com.mixplorer.silver" -> "MiXplorer Silver"
        else -> label
    }
}

object ExternalPickerPolicy {
    // The regular Android picker remains independently available. Do not duplicate its usual handlers.
    private val systemPickerPackages = setOf("com.android.documentsui", "com.google.android.documentsui")
    private val preferredPackages = listOf("com.mixplorer", "com.mixplorer.silver")

    fun actions(target: FilesystemSelectionTarget): List<ExternalPickerAction> =
        ExternalPickerAction.entries.filter { action ->
            action.kind in StoragePickerPolicy.providerKinds(target) && (!target.destination || action == ExternalPickerAction.OpenTree) && (!target.editor || !action.transientOnly)
        }

    /** One route per package and action. Prefer OPEN_DOCUMENT, but preserve an explicit transient alternative. */
    fun choices(target: FilesystemSelectionTarget, ownPackage: String, handlers: List<ExternalPickerHandler>): List<ExternalPickerHandler> =
        handlers.filter { it.packageName != ownPackage && it.packageName !in systemPickerPackages && it.action in actions(target) }
            .sortedWith(compareBy<ExternalPickerHandler>(
                { preferredPackages.indexOf(it.packageName).let { rank -> if (rank < 0) preferredPackages.size else rank } },
                { it.packageName }, { it.action.ordinal }, { it.activityName },
            ))
            .distinctBy { it.packageName to it.action }

    fun multiple(target: FilesystemSelectionTarget, action: ExternalPickerAction): Boolean =
        target == FilesystemSelectionTarget.BackupSource && action.kind == PickerProviderKind.Document

    /** GET_CONTENT is a transient import, never a request to retain a new persistent grant. */
    fun mayRetainGrant(action: ExternalPickerAction, returnedPersistable: Boolean): Boolean =
        !action.transientOnly && returnedPersistable
}
