package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.remotes.BKX_GOOGLE_DRIVE_ROOT_URI

/** Platform-independent selection policy, shared by the Compose picker and ViewModel. */
object StoragePickerBehaviorCases {
    private val source = FilesystemSelectionTarget.BackupSource
    private val destination = FilesystemSelectionTarget.BackupDestination
    private val native = StorageEndpoint.NativePath("/storage/emulated/0")
    private val root = StorageEndpoint.PrivilegedPath("/data/data/com.termux/files/home")
    private val usb = StorageEndpoint.RemovableVolume("/storage/usb", "ABCD")
    private val remote = StorageEndpoint.Rclone("rclone://remote/")
    private val drive = StorageEndpoint.Rclone(BKX_GOOGLE_DRIVE_ROOT_URI)
    private val tree = StorageEndpoint.SafTree("content://documents/tree/USB%3A")
    private val document = StorageEndpoint.SafDocument("content://documents/document/abc")
    private val skybind = StorageEndpoint.Skybind("remote")
    private val catalog = listOf(
        StorageCatalogEntry("Internal", StorageCapabilityDiscovery.local(native, true, null)),
        StorageCatalogEntry("Termux", StorageCapabilityDiscovery.local(root, false, null)),
        StorageCatalogEntry("USB", StorageCapabilityDiscovery.local(usb, true, null, LocalStorageObservation(mounted = true, readOnlyMount = true))),
        StorageCatalogEntry("Remote", StorageCapabilityDiscovery.rclone(remote, true, true)),
        StorageCatalogEntry("Drive", StorageCapabilityDiscovery.rclone(drive, true, true)),
        StorageCatalogEntry("Folder", StorageCapabilityDiscovery.saf(tree, true)),
        StorageCatalogEntry("File", StorageCapabilityDiscovery.saf(document, true)),
        StorageCatalogEntry("Skybind", StorageCapabilityDiscovery.skybind(skybind)),
    )

    fun routesAndCatalog() {
        fun choices(target: FilesystemSelectionTarget, boundary: String? = null) = StoragePickerPolicy.catalogChoices(target, catalog, boundary)
        val sourceChoices = choices(source)
        check(sourceChoices.map { it.endpoint }.toSet() == setOf(native, root, usb, tree, document))
        check(sourceChoices.single { it.endpoint == root }.enabled.not())
        check(sourceChoices.single { it.endpoint == usb }.enabled)
        val destChoices = choices(destination)
        check(destChoices.map { it.endpoint }.toSet() == setOf(native, root, usb, remote, drive))
        check(choices(FilesystemSelectionTarget.Archive).any { it.endpoint == document })
        check(choices(FilesystemSelectionTarget.Archive).none { it.endpoint == tree })
        check(choices(FilesystemSelectionTarget.TransferPushSource).none { it.endpoint.route == StorageRoute.Rclone })
        check(choices(FilesystemSelectionTarget.TransferPullDestination).none { it.endpoint.route == StorageRoute.Rclone })
        check(choices(FilesystemSelectionTarget.RepositoryLocal).none { it.endpoint.route == StorageRoute.Rclone })
        check(choices(FilesystemSelectionTarget.RepositoryRemote).map { it.endpoint } == listOf(remote))
        check(choices(FilesystemSelectionTarget.RepositoryManagedDrive, BKX_GOOGLE_DRIVE_ROOT_URI).map { it.endpoint } == listOf(drive))
        check(choices(FilesystemSelectionTarget.SavedJobSource).none { it.endpoint.route == StorageRoute.Saf })
        check(choices(FilesystemSelectionTarget.SavedJobDestination).none { it.endpoint.route == StorageRoute.Saf })
        check(choices(destination).none { it.endpoint == skybind })
        check(StoragePickerPolicy.routeLabel(root).contains("required"))
        check(StoragePickerPolicy.routeLabel(tree).contains("staged"))
        check(StoragePickerPolicy.selectionIssue(destination, "/storage/usb/backup", null, catalog) != null)
        check(StoragePickerPolicy.selectionIssue(destination, "/storage//usb/./backup", null, catalog) != null)
        check(AndroidPathPolicy.canonicalize("/a/../b/.//c") == "/b/c")
        check(StoragePickerPolicy.selectionIssue(source, "/storage/usb/backup", null, catalog) == null)
        check(StoragePickerPolicy.selectionIssue(destination, "/storage/usb2/backup", null, catalog) != null)
        val secondary = StorageCatalogEntry("Secondary", StorageCapabilityDiscovery.local(StorageEndpoint.NativePath("/storage/secondary"), true, null, LocalStorageObservation(exists = true, mounted = true)))
        check(StoragePickerPolicy.selectionIssue(destination, "/storage/secondary/backup", null, catalog + secondary) == null)
        check(StoragePickerPolicy.selectionIssue(destination, "/storage/secondary/backup", null, catalog + listOf(secondary, secondary)) != null)
        check(RemovableVolumePolicy.observedSelection("/storage/secondary/backup", catalog) == null)
        check(StoragePickerPolicy.selectionIssue(destination, "/proc", null, catalog) != null)
        check(StoragePickerPolicy.selectionIssue(destination, native.path, null, catalog) == null)
    }

    fun scopeAndProvider() {
        val managed = FilesystemSelectionTarget.RepositoryManagedDrive
        val base = BKX_GOOGLE_DRIVE_ROOT_URI
        check(StoragePickerPolicy.acceptsPath(managed, "$base/a%20b", base))
        check(StoragePickerPolicy.acceptsPath(managed, base, base))
        check(!StoragePickerPolicy.acceptsPath(managed, "rclone://other/root"))
        check(StoragePickerPolicy.selectionIssue(managed, base, base, catalog) != null)
        check(StoragePickerPolicy.selectionIssue(managed, "$base/a%20b", base, catalog) == null)
        listOf("$base/../secret", "$base/%2e%2e/secret", "$base/%2fsecret", "$base-other", "rclone://other/BKX", "/storage/emulated/0").forEach {
            check(!StoragePickerPolicy.acceptsPath(managed, it, base)) { it }
        }
        check(!StoragePickerPolicy.acceptsPath(destination, "rclone://bkx-google-drive/"))
        listOf("content://documents/tree/a", "relative", "rclone://user@remote/a", "/a/../b", "/a\\..\\b", "/a\u0000b", "/a\nb").forEach {
            check(!StoragePickerPolicy.acceptsPath(destination, it)) { it }
        }
        check(StoragePickerPolicy.acceptsProvider(source, PickerProviderKind.Tree, tree.uri))
        check(StoragePickerPolicy.acceptsProvider(source, PickerProviderKind.Document, document.uri))
        check(!StoragePickerPolicy.acceptsProvider(destination, PickerProviderKind.Tree, tree.uri))
        check(!StoragePickerPolicy.acceptsProvider(source, PickerProviderKind.Tree, "file:///storage/a"))
        check(StoragePickerPolicy.acceptsProvider(FilesystemSelectionTarget.Archive, PickerProviderKind.Document, document.uri))
    }

    fun listingAndEditor() {
        val folder = FilesystemBrowserEntry("${native.path}/folder", "folder", FilesystemEntryKind.Directory)
        val file = FilesystemBrowserEntry("${native.path}/file", "file", FilesystemEntryKind.File)
        val link = FilesystemBrowserEntry("${native.path}/link", "link", FilesystemEntryKind.Symlink)
        val browser = FilesystemBrowserUiState(open = true, target = source, currentPath = native.path, entries = listOf(folder, file, link), listedPath = native.path, requestId = "pick-1")
        check(browser.canUseCurrentFolder && browser.canSelect(file.path, false))
        check(!browser.canSelect(link.path, false) && !browser.canSelect("/other", false))
        // Repeated or contradictory rows after pagination require a fresh listing.
        check(!browser.copy(entries = browser.entries + file).canSelect(file.path, false))
        check(!browser.copy(entries = browser.entries + file.copy(kind = FilesystemEntryKind.Symlink)).canSelect(file.path, false))
        check(!browser.canSelect(file.path, true) && !browser.canSelect(folder.path, false))
        check(!browser.canSelect(folder.path, true))
        check(browser.copy(currentPath = folder.path, listedPath = folder.path).canSelect(folder.path, true))
        listOf(browser.copy(loading = true), browser.copy(error = "denied"), browser.copy(listedPath = null), browser.copy(currentPath = "/different"), browser.copy(open = false)).forEach {
            check(!it.canUseCurrentFolder && !it.canSelect(file.path, false))
        }
        check(!browser.copy(target = destination).canSelect(file.path, false))
        check(!browser.copy(target = FilesystemSelectionTarget.Archive).canUseCurrentFolder)
        check(!browser.copy(folderOnlyOverride = true).canSelect(file.path, false))
        check(StoragePickerPolicy.savedPaths("/a,b\n/b\n/a,b") == listOf("/a,b", "/b"))
        check(StoragePickerPolicy.appendSavedSource("/a,b", "/c", false) == "/a,b\n/c")
        check(StoragePickerPolicy.appendSavedSource("/a,b", "/a,b", false) == "/a,b")
        check(StoragePickerPolicy.appendSavedSource("/a,b", "/c", true) == "/c")
    }

    @JvmStatic fun main(args: Array<String>) {
        StorageEndpointBehaviorCases.identities()
        StorageEndpointBehaviorCases.localEvidence()
        StorageEndpointBehaviorCases.providerEvidence()
        println("STG01 production endpoint behavioral cases: PASS (3 groups)")
        routesAndCatalog()
        scopeAndProvider()
        listingAndEditor()
        println("STG02 production picker behavioral cases: PASS (3 groups)")
    }
}
