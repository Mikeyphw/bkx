package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.remotes.RcloneRemoteProfile

/** The same production-model cases run on the host Kotlin CLI and in hosted JUnit. */
object StorageEndpointBehaviorCases {
    private fun rejected(block: () -> Unit) {
        check(runCatching(block).exceptionOrNull() is IllegalArgumentException)
    }

    fun identities() {
        val native = StorageEndpoint.NativePath("/storage/emulated/0")
        val root = StorageEndpoint.PrivilegedPath("/data/adb")
        val uri = "content://documents/tree/USB%3A"
        val doc = StorageEndpoint.SafDocument("content://documents/document/a%2Fb")
        val tree = StorageEndpoint.SafTree(uri)
        val removable = StorageEndpoint.RemovableVolume("/storage/1234-ABCD", "1234-ABCD")
        check(native.route == StorageRoute.Native && root.route == StorageRoute.Root)
        check(doc.route == StorageRoute.Saf && tree.uri == uri)
        check(removable.kind == RemovableKind.Unknown && removable.volumeUuid == "1234-ABCD")
        check(removable.copy(volumeUuid = null).volumeUuid == null)
        check(removable.copy(privileged = true).route == StorageRoute.Root)
        check(removable.copy(kind = RemovableKind.Usb) != removable.copy(kind = RemovableKind.Sd))
        check(StorageEndpoint.Rclone("rclone://remote/a b").route == StorageRoute.Rclone)
        check(StorageEndpoint.Skybind("remote", "a/b").route == StorageRoute.Skybind)
        check(StorageEndpoint.fromLegacyLocation(native.path) == native)
        check(StorageEndpoint.fromLegacyLocation(root.path, true) == root)
        check(StorageEndpoint.fromLegacyLocation(uri) == null)
        check(StorageEndpoint.fromLegacyLocation("relative") == null)
        check(StorageEndpoint.fromLegacyLocation("rclone://remote/") == StorageEndpoint.Rclone("rclone://remote/"))
        rejected { StorageEndpoint.NativePath(uri) }
        rejected { StorageEndpoint.NativePath("/a\u0000b") }
        rejected { StorageEndpoint.PrivilegedPath("relative") }
        rejected { StorageEndpoint.SafTree("file:///storage/a") }
        rejected { StorageEndpoint.SafDocument("content:///a") }
        rejected { StorageEndpoint.SafDocument(uri) }
        rejected { StorageEndpoint.SafTree(doc.uri) }
        rejected { StorageEndpoint.SafTree("content://documents/tree/a/document/b") }
        rejected { StorageEndpoint.SafTree("content://documents/tree//a") }
        check(StorageEndpoint.SafDocument("content://documents/tree/a/document/b").route == StorageRoute.Saf)
        check(StorageEndpoint.SafDocument("content://external.provider/import/42?format=raw").route == StorageRoute.Saf)
        rejected { StorageEndpoint.RemovableVolume("/", null) }
        rejected { StorageEndpoint.RemovableVolume("/mnt/usb", "a/b") }
        listOf("rclone://u@remote/", "rclone://remote/a?token=x", "rclone://remote/a#key", "rclone://remote/%00", "rclone://remote/%xy").forEach {
            rejected { StorageEndpoint.Rclone(it) }
            check(StorageEndpoint.fromLegacyLocation(it) == null)
        }
        listOf("/a", "a/../b", "a/./b", "a//b", "a\\b", "a:b", "a%2Fb", "a?b", "a#b", "a\u0000b", "a\nb", "a/", "a".repeat(4097)).forEach {
            rejected { StorageEndpoint.Skybind("remote", it) }
        }
        rejected { StorageEndpoint.Skybind("-remote") }
        check(StorageEndpoint.Skybind("remote").relativePath == "")
    }

    fun localEvidence() {
        val endpoint = StorageEndpoint.NativePath("/storage/emulated/0")
        val map = mutableMapOf(StorageCapability.Read to CapabilityAssessment(CapabilityState.Available, "observed"))
        val snapshot = StorageCapabilityReport(endpoint, map)
        map.clear()
        check(snapshot[StorageCapability.Read].state == CapabilityState.Available)
        check(snapshot.all().keys == StorageCapability.entries.toSet())
        check(snapshot[StorageCapability.Write].state == CapabilityState.Unknown)
        rejected { StorageCapabilityReport(endpoint, freeBytes = 1) }
        rejected { LocalStorageObservation(freeBytes = -1) }
        val observations = LocalStorageObservation(true, true, true, true, 4096L, true)
        val available = StorageCapabilityDiscovery.local(endpoint, true, null, observations)
        check(available[StorageCapability.Metadata].state == CapabilityState.Available)
        check(available[StorageCapability.FreeSpace].state == CapabilityState.Available && available.freeBytes == 4096L)
        listOf(StorageCapability.Read, StorageCapability.List, StorageCapability.Write, StorageCapability.Seek, StorageCapability.AtomicPublication, StorageCapability.PreserveMetadata).forEach {
            check(available[it].state == CapabilityState.Unknown)
        }
        val blocked = StorageCapabilityDiscovery.local(endpoint, false, null, observations)
        check(blocked.all().values.all { it.state == CapabilityState.Unavailable } && blocked.freeBytes == null)
        val volume = StorageEndpoint.RemovableVolume("/storage/usb", null)
        check(StorageCapabilityDiscovery.local(volume, true, null, observations.copy(mounted = false)).all().values.all { it.state == CapabilityState.Unavailable })
        val readOnly = StorageCapabilityDiscovery.local(volume, true, null, observations.copy(readOnlyMount = true))
        check(readOnly[StorageCapability.Write].state == CapabilityState.Unavailable)
        check(readOnly[StorageCapability.Delete].state == CapabilityState.Unavailable)
        check(readOnly[StorageCapability.AtomicPublication].state == CapabilityState.Unavailable)
        check(StorageCapabilityDiscovery.local(endpoint, true, "protected", observations)[StorageCapability.Rename].state == CapabilityState.Unavailable)
        val unreadable = StorageCapabilityDiscovery.local(endpoint, true, null, observations.copy(readable = false))
        check(unreadable[StorageCapability.Read].state == CapabilityState.Unavailable && unreadable[StorageCapability.List].state == CapabilityState.Unavailable)
        val root = StorageEndpoint.PrivilegedPath("/data/adb")
        check(StorageCapabilityDiscovery.local(root, true, null)[StorageCapability.Read].state == CapabilityState.Unknown)
        rejected { StorageCapabilityDiscovery.local(StorageEndpoint.SafTree("content://p/tree/a"), true, null) }
    }

    fun providerEvidence() {
        val tree = StorageEndpoint.SafTree("content://p/tree/a")
        val doc = StorageEndpoint.SafDocument("content://p/document/a")
        val denied = StorageCapabilityDiscovery.saf(tree, false, stagedReadObserved = true, writeGrant = false)
        check(denied[StorageCapability.Read].state == CapabilityState.Unavailable)
        check(denied[StorageCapability.Write].reason.contains("grant"))
        val granted = StorageCapabilityDiscovery.saf(tree, true, writeGrant = true)
        check(granted[StorageCapability.Read].state == CapabilityState.Unknown)
        check(granted[StorageCapability.Write].state == CapabilityState.Unknown)
        val staged = StorageCapabilityDiscovery.saf(tree, null, stagedReadObserved = true)
        check(staged[StorageCapability.Read].state == CapabilityState.Available && staged[StorageCapability.List].state == CapabilityState.Available)
        check(StorageCapabilityDiscovery.saf(doc, true, true)[StorageCapability.List].state == CapabilityState.Unavailable)
        val profile = RcloneRemoteProfile("remote", "local")
        check(profile.storageEndpoint == StorageEndpoint.Rclone("rclone://remote/"))
        check(profile.capabilities(true, true)!!.all().values.all { it.state == CapabilityState.Unknown })
        check(profile.capabilities(false, true)!!.all().values.all { it.state == CapabilityState.Unavailable })
        check(profile.capabilities(true, false)!!.all().values.all { it.state == CapabilityState.Unavailable })
        check(RcloneRemoteProfile("a@b", "local").storageEndpoint == null)
        val skybind = StorageCapabilityDiscovery.skybind(StorageEndpoint.Skybind("remote"))
        check(skybind.all().filterValues { it.state == CapabilityState.Unknown }.keys == setOf(StorageCapability.List, StorageCapability.Metadata))
        check(skybind.all().values.none { it.state == CapabilityState.Available })
        check(StorageCatalogEntry("Remote", skybind).endpoint == skybind.endpoint)
        rejected { StorageCatalogEntry("", skybind) }
    }

    @JvmStatic fun main(args: Array<String>) {
        identities()
        localEvidence()
        providerEvidence()
        println("STG01 production endpoint behavioral cases: PASS (3 groups)")
    }
}
