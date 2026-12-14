package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*

object StorageExternalAppBehaviorCases {
    private val self = "org.bkx"
    private val backup = FilesystemSelectionTarget.BackupSource
    private fun handler(pkg: String, action: ExternalPickerAction, activity: String = "Picker") =
        ExternalPickerHandler(pkg, "$pkg.$activity", "Activity label", action)
    private val fixtures = listOf(
        handler("com.mixplorer", ExternalPickerAction.OpenDocument, "Z"),
        handler("com.mixplorer", ExternalPickerAction.OpenDocument, "A"),
        handler("com.mixplorer", ExternalPickerAction.GetContent),
        handler("com.mixplorer", ExternalPickerAction.OpenTree),
        handler("example.photos", ExternalPickerAction.GetContent),
        handler(self, ExternalPickerAction.OpenDocument),
        handler("com.android.documentsui", ExternalPickerAction.OpenTree),
    )
    fun groupingAndExactRoutes() {
        val labels = mapOf("com.mixplorer" to "MiXplorer Beta", "example.photos" to "Photos")
        val groups = StorageExternalAppPolicy.groups(backup, self, fixtures, labels)
        check(groups.map { it.label } == listOf("MiXplorer Beta", "Photos"))
        check(groups.flatMap { it.routes } == ExternalPickerPolicy.choices(backup, self, fixtures))
        check(groups.first().directRoute == null && groups.last().directRoute == fixtures[4])
        check(groups.first().routes.first().activityName == "com.mixplorer.A")
        check(groups == StorageExternalAppPolicy.groups(backup, self, fixtures.reversed(), labels))
        check(groups.first().description == "Select files · Select folder · Import files")
    }
    fun targetAndGrantBoundaries() {
        for (target in FilesystemSelectionTarget.entries) {
            val groups = StorageExternalAppPolicy.groups(target, self, fixtures, emptyMap())
            check(groups.flatMap { it.routes } == ExternalPickerPolicy.choices(target, self, fixtures))
            check(groups.all { it.routes.isNotEmpty() && it.routes.all { route -> route.packageName == it.packageName } })
        }
        val dest = StorageExternalAppPolicy.groups(FilesystemSelectionTarget.BackupArchiveDestination, self, fixtures, emptyMap()).single()
        check(dest.directRoute == fixtures[3])
        check(StorageExternalAppPolicy.actionDetail(dest.directRoute!!.action, FilesystemSelectionTarget.BackupArchiveDestination).contains("read/write"))
        check(StorageExternalAppPolicy.actionDetail(ExternalPickerAction.GetContent, backup).contains("Temporary access only"))
        check(!ExternalPickerPolicy.mayRetainGrant(ExternalPickerAction.GetContent, true))
    }
    fun labelsAndMissingMetadata() {
        val input = listOf(handler("a.files", ExternalPickerAction.OpenDocument), handler("b.files", ExternalPickerAction.GetContent), handler("c.files", ExternalPickerAction.OpenTree), handler("d.files", ExternalPickerAction.OpenTree))
        val groups = StorageExternalAppPolicy.groups(backup, self, input,
            mapOf("a.files" to "  Photos\n\u202e ", "b.files" to "photos", "c.files" to "c.files"))
        check(groups.map { it.label } == listOf("Photos", "photos (2)", "File app", "File app (2)"))
        check(groups.none { it.label == it.packageName })
        check(StorageExternalAppPolicy.groups(backup, self, emptyList(), emptyMap()).isEmpty())
    }
    @JvmStatic fun main(args: Array<String>) {
        groupingAndExactRoutes(); targetAndGrantBoundaries(); labelsAndMissingMetadata()
        println("STGUI05 external application presentation: 3 groups PASS")
    }
}
