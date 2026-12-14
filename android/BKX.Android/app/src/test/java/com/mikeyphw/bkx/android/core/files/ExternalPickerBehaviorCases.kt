package com.mikeyphw.bkx.android.core.files

/** The platform discovery adapter delegates every route decision to this policy. */
object ExternalPickerBehaviorCases {
    private val backup = FilesystemSelectionTarget.BackupSource
    private val destination = FilesystemSelectionTarget.BackupArchiveDestination
    private val mix = "com.mixplorer"
    private val silver = "com.mixplorer.silver"
    private fun handler(pkg: String, action: ExternalPickerAction, activity: String = "$pkg.Picker") =
        ExternalPickerHandler(pkg, activity, "File app", action)

    fun operationBoundaries() {
        for (target in FilesystemSelectionTarget.entries) {
            val expected = when (target) {
                backup -> setOf(ExternalPickerAction.OpenDocument, ExternalPickerAction.OpenTree, ExternalPickerAction.GetContent)
                FilesystemSelectionTarget.Archive -> setOf(ExternalPickerAction.OpenDocument, ExternalPickerAction.GetContent)
                FilesystemSelectionTarget.SavedArchiveSource -> setOf(ExternalPickerAction.OpenDocument, ExternalPickerAction.OpenTree)
                FilesystemSelectionTarget.SavedArchiveDestination, destination, FilesystemSelectionTarget.TransferSource, FilesystemSelectionTarget.TransferPushSource -> setOf(ExternalPickerAction.OpenTree)
                else -> emptySet()
            }
            check(ExternalPickerPolicy.actions(target).toSet() == expected) { target }
            for (action in ExternalPickerAction.entries) {
                check(ExternalPickerPolicy.multiple(target, action) == (target == backup && action.kind == PickerProviderKind.Document))
            }
        }
    }

    fun advertisedChoices() {
        val other = "example.files"
        val self = "com.mikeyphw.bkx.android"
        val handlers = listOf(
            handler(other, ExternalPickerAction.GetContent),
            handler(mix, ExternalPickerAction.GetContent),
            handler(silver, ExternalPickerAction.OpenTree),
            handler(mix, ExternalPickerAction.OpenDocument, "$mix.ZPicker"),
            handler(mix, ExternalPickerAction.OpenDocument, "$mix.APicker"),
            handler(mix, ExternalPickerAction.OpenTree),
            handler(self, ExternalPickerAction.OpenDocument),
            handler("com.android.documentsui", ExternalPickerAction.OpenTree),
            handler("com.google.android.documentsui", ExternalPickerAction.OpenDocument),
        )
        val choices = ExternalPickerPolicy.choices(backup, self, handlers)
        check(choices.map { it.packageName } == listOf(mix, mix, mix, silver, other))
        check(choices.first().action == ExternalPickerAction.OpenDocument && choices.first().activityName == "$mix.APicker")
        check(choices.first().displayName == "MiXplorer" && choices[3].displayName == "MiXplorer Silver")
        check(choices[2].action == ExternalPickerAction.GetContent && choices.last().action == ExternalPickerAction.GetContent)
        check(ExternalPickerPolicy.choices(backup, self, handlers.reversed()) == choices)
        check(ExternalPickerPolicy.choices(destination, self, handlers).map { it.packageName } == listOf(mix, silver))
        check(ExternalPickerPolicy.choices(destination, self, listOf(handler(mix, ExternalPickerAction.GetContent))).isEmpty())
        check(ExternalPickerPolicy.choices(backup, self, emptyList()).isEmpty())
        check(runCatching { ExternalPickerHandler(mix, "$mix.Picker", "Fake\nname", ExternalPickerAction.GetContent) }.isFailure)
    }

    fun grantAndResultBoundaries() {
        for (action in ExternalPickerAction.entries) {
            check(!ExternalPickerPolicy.mayRetainGrant(action, false))
            check(ExternalPickerPolicy.mayRetainGrant(action, true) == !action.transientOnly)
            val document = "content://external.provider/document/item%2Fopaque"
            val tree = "content://external.provider/tree/USB%3A"
            check(StoragePickerPolicy.acceptsProvider(backup, action.kind, document) == (action.kind == PickerProviderKind.Document))
            check(StoragePickerPolicy.acceptsProvider(backup, action.kind, tree) == (action.kind == PickerProviderKind.Tree))
            check(!StoragePickerPolicy.acceptsProvider(backup, action.kind, "file:///storage/emulated/0/private"))
            check(!StoragePickerPolicy.acceptsProvider(backup, action.kind, "/data/adb/private"))
            check(!StoragePickerPolicy.acceptsProvider(destination, action.kind, document))
            check(!StoragePickerPolicy.acceptsProvider(destination, action.kind, "content://external.provider/tree/a/document/b"))
            check(!StoragePickerPolicy.acceptsProvider(destination, action.kind, "content://external.provider/tree//a"))
            check(StoragePickerPolicy.acceptsProvider(destination, action.kind, tree) == (action == ExternalPickerAction.OpenTree))
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        ProviderDestinationBehaviorCases.main(args)
        operationBoundaries(); advertisedChoices(); grantAndResultBoundaries()
        println("STG05 external picker behavior: 3 groups PASS")
    }
}
