package com.mikeyphw.bkx.android.feature.home

import com.mikeyphw.bkx.android.core.files.*
import org.junit.Test

class IndexedDirectoryProjectionTest {
    private val path = "/storage/emulated/0"
    private val options = StorageViewOptions(query = "archive", sort = StorageSort.Size, descending = true,
        filter = StorageKindFilter.Files, advanced = StorageAdvancedFilter("tar.gz", StorageSizeFilter.Small))
    private val wire = requireNotNull(options.backendProjection())
    private fun page(offset: Int, count: Int, total: Int, projection: String = wire) = StructuredDirectoryPage(2,
        path,path,"native","snap","",true,500,500,offset,count,total,offset+count<total,projection)
    private fun read(m: StructuredDirectoryPage, previous: Int? = null, version: Int? = null, replay: Boolean = false) =
        FilesystemPaginationPolicy.readPage(m.offset,m.returned,"",previous,path,true,"snap",null,
            path.takeIf { previous != null },m,wire,version,replay)
    @Test fun adaptivePagesValidateActualOffsetsAndExactProjection() {
        check(read(page(0,73,1000))?.nextOffset == 73)
        check(read(page(0,73,500_001)) == null)
        check(read(page(73,101,1000),1000,2)?.nextOffset == 174)
        check(read(page(174,0,1000),1000,2) == null)
        check(read(page(73,101,999),1000,2) == null)
        check(read(page(73,101,1000,"wrong"),1000,2) == null)
        check(read(page(73,101,1000).copy(version=1),1000,2) == null)
        check(read(page(0,73,1000),1000,2,true)?.nextOffset == 73)
    }
    @Test fun projectionWireExcludesPresentationAndEscapesInput() {
        check(StorageViewOptions().backendProjection() == "")
        check(options.copy(layout=StorageLayout.Grid, thumbnails=true).backendProjection() == wire)
        check(wire.contains("\"extensions\":[\"tar.gz\"]") && wire.contains("\"max_size_exclusive\":1048576"))
        check(StorageViewOptions(query="a\"b\\c\n").backendProjection()?.contains("a\\\"b\\\\c") == true)
        check(options.copy(advanced=StorageAdvancedFilter("../bad")).backendProjection() == null)
    }
    @Test fun globallyProjectedWindowDoesNotAccumulateOrResort() {
        val rows = listOf(FilesystemBrowserEntry("$path/b.tar.gz","b.tar.gz",FilesystemEntryKind.File,20),
            FilesystemBrowserEntry("$path/a.tar.gz","a.tar.gz",FilesystemEntryKind.File,10))
        val state = FilesystemBrowserUiState(open=true,target=FilesystemSelectionTarget.BackupSource, currentPath=path,listedPath=path,
            requestId="r",listingSnapshotId="snap",listingVersion=2,listingProjection=wire,listingTotal=1000,
            entries=rows,nextOffset=173,windowStarts=listOf(0,73),windowPageCount=1)
        val view = StorageDirectoryViewPolicy.resolve(state,options)
        check(view.indexed && view.entries===rows && view.loadedCount==1000 && view.windowStart==73 && view.windowEnd==173)
        check(StorageDirectoryViewPolicy.automaticPage(state,options,false)==null)
        check(state.nextPageRequest()?.offset==173)
        check(state.previousWindowRequest()?.offset==0 && state.previousWindowRequest()?.replay==true)
        check(state.copy(loading=true).previousWindowRequest()==null)
        check(StorageDirectoryViewPolicy.resolve(state,options.copy(query="changed")).entries.isEmpty())
    }
    @Test fun windowPolicyBoundsAccumulationAndReplaysPreviousWindows() {
        val s = FilesystemBrowserUiState(listingVersion=2, windowPageCount=4, windowStarts=listOf(0,1740))
        val next = FilesystemPaginationPolicy.windowPlan(s,3456,true,false)
        check(next.replace && next.count==1 && next.starts==listOf(0,1740,3456))
        val replay = FilesystemPaginationPolicy.windowPlan(s,0,true,true)
        check(replay.replace && replay.count==1 && replay.starts==listOf(0))
        val append = FilesystemPaginationPolicy.windowPlan(s.copy(windowPageCount=2),3000,true,false)
        check(!append.replace && append.count==3 && append.starts==s.windowStarts)
        val projected = FilesystemPaginationPolicy.windowPlan(s.copy(listingProjection=wire,windowPageCount=1),2000,true,false)
        check(projected.replace && projected.count==1)
    }
    @Test fun pauseRequiresExactLiveProjectionAndDiscardsUnconfirmedRows() {
        val s = FilesystemBrowserUiState(open=true,loading=true,projectionLoading=true,listingVersion=2,requestId="r",listingSnapshotId="snap",listingProjection=wire)
        val paused = requireNotNull(FilesystemPaginationPolicy.pauseProjection(s,"r","snap",42))
        check(paused.projectionPaused && !paused.loading && !paused.listingCurrent && paused.listingRevision==42L)
        check(FilesystemPaginationPolicy.pauseProjection(s,"old","snap",42)==null)
        check(FilesystemPaginationPolicy.pauseProjection(s,"r","old",42)==null)
        check(FilesystemPaginationPolicy.pauseProjection(s.copy(basketVerificationPending=true),"r","snap",42)==null)
    }
    @Test fun rawProjectionContinuationCannotBeRestoredAsSelectableOrdinaryPage() {
        val criteria = requireNotNull(options.criteria())
        val request = FilesystemPageRequest("r", path, true, 42, 64)
        val raw = FilesystemBrowserUiState(open=true, target=FilesystemSelectionTarget.BackupSource,
            currentPath=path, requestId="r", listingSnapshotId="snap", listingRevision=42,
            listingTotal=1000, listingPageSize=64, loading=true, loadingPage=request,
            listingProjection=wire, localProjectionCriteria=criteria, requestedProjectionCriteria=criteria,
            projectionLoading=true)
        check(FilesystemPaginationPolicy.pauseContinuation(raw, request, 43)==null)
        val paused = requireNotNull(FilesystemPaginationPolicy.pauseProjection(raw,"r","snap",43))
        check(paused.projectionIncomplete && !paused.canUseCurrentFolder)
        check(!paused.canSelect("$path/archive.tar.gz", false))
        check(paused.requestedProjectionCriteria == criteria)
        val interrupted = raw.copy(projectionLoading=false, loading=false, listedPath=path)
        check(interrupted.projectionIncomplete && !interrupted.canUseCurrentFolder)
        val ordinary = raw.copy(projectionLoading=false, localProjectionCriteria=null, requestedProjectionCriteria=null, listingProjection="")
        check(FilesystemPaginationPolicy.pauseContinuation(ordinary,request,43)!=null)
    }
    @Test fun legacyProjectionRenegotiatesOnlyOnValidFirstPage() {
        val summary = "Listed 500 of 501 entries in $path. More entries are available."
        val v1 = page(0, 500, 501, "").copy(version=1)
        fun fallback(metadata: StructuredDirectoryPage?, offset: Int = 0, previous: Int? = null,
                     text: String = summary, replay: Boolean = false) =
            FilesystemPaginationPolicy.legacyProjectionFallback(offset, 500, text, path, true,
                "snap", null, metadata, wire, previous, replay)
        check(fallback(null))
        check(fallback(v1))
        check(!fallback(v1.copy(snapshotId="foreign")))
        check(!fallback(v1.copy(version=2)))
        check(!fallback(null, text="malformed"))
        check(!fallback(null, previous=2))
        check(!fallback(null, offset=500))
        check(!fallback(null, replay=true))
    }
    @Test fun legacyAdmissionKeepsBoundAndDoesNotClaimCompleteness() {
        for (version in 0..1) {
            var state = FilesystemBrowserUiState(open=true,target=FilesystemSelectionTarget.BackupSource,
                currentPath=path,listedPath=path,requestId="r",listingVersion=version, listingTotal=6000,
                listingSnapshotId="snap")
            val total = 6000
            fun rows(offset: Int) = (offset until offset+500).map { i ->
                FilesystemBrowserEntry("$path/entry-$i", "entry-$i", FilesystemEntryKind.File)
            }
            for (offset in 0 until total step 500) {
                val next = (offset+500).takeIf { it < total }
                val response = FilesystemPaginationPolicy.Page(total,next,path,version)
                val plan = FilesystemPaginationPolicy.windowPlan(state,offset,offset!=0,false)
                val window = requireNotNull(FilesystemPaginationPolicy.admitWindow(state,response,offset,offset!=0,plan,rows(offset)).window)
                check(window.legacyWindowed && window.entries.size <= 2000)
                check(window.legacyIdentities.size == offset+500)
                state=state.copy(entries=window.entries, nextOffset=next, windowStarts=window.plan.starts,
                    windowPageCount=window.plan.count, legacyWindowed=window.legacyWindowed, legacyIdentities=window.legacyIdentities)
                check(StorageDirectoryViewPolicy.automaticPage(state,options,false)==null)
                val view=StorageDirectoryViewPolicy.resolve(state,options)
                check(view.legacyWindowed && view.summary.contains("Global search and ordering unavailable"))
                check(view.more == (next!=null))
                check(state.nextPageRequest()?.offset==next)
                if (offset==2000) {
                    check(state.entries.none { it.path=="$path/entry-0" })
                    val duplicate = FilesystemPaginationPolicy.admitWindow(state,response,offset+500,true,
                        FilesystemPaginationPolicy.windowPlan(state,offset+500,true,false),rows(0))
                    check(duplicate.window==null) // discarded rows still protected
                }
            }
            check(state.windowStart==4000 && state.previousWindowRequest()==null)
            check(StorageListingStatusPolicy.resolve(state,StorageDirectoryViewPolicy.resolve(state,options),options).phase==StorageListingPhase.Ready)
        }
        val large = FilesystemBrowserEntry("x".repeat(FilesystemPaginationPolicy.MAX_LEGACY_TEXT_CHARS),"x",FilesystemEntryKind.File)
        check(!FilesystemPaginationPolicy.legacyTextFits(emptyList(),listOf(large)))
        check(FilesystemPaginationPolicy.legacyTextFits(emptyList(),listOf(large.copy(path="/a"))))
    }
    @Test fun smallLegacyDirectoryStillGetsWholeFolderProjection() {
        val total=3500
        var s=FilesystemBrowserUiState(open=true, target=FilesystemSelectionTarget.BackupSource,
            currentPath=path, listedPath=path, requestId="r", listingVersion=1, listingTotal=total, listingSnapshotId="snap")
        for (offset in 0 until total step 500) {
            val next=(offset+500).takeIf { it < total }
            val rows=(offset until offset+500).map { FilesystemBrowserEntry("$path/entry-$it","entry-$it",FilesystemEntryKind.File) }
            val w=requireNotNull(FilesystemPaginationPolicy.admitWindow(s,FilesystemPaginationPolicy.Page(total,next,path,1),offset,offset!=0,
                FilesystemPaginationPolicy.windowPlan(s,offset,offset!=0,false),rows).window)
            check(!w.legacyWindowed && w.entries.size==offset+500)
            s=s.copy(entries=w.entries,nextOffset=next,windowStarts=w.plan.starts,windowPageCount=w.plan.count,legacyIdentities=w.legacyIdentities)
            check(StorageDirectoryViewPolicy.automaticPage(s,StorageViewOptions(query="entry-3499"),false)?.offset==next)
        }
        val result=StorageDirectoryViewPolicy.resolve(s,StorageViewOptions(query="entry-3499"))
        check(!result.more && result.entries.single().name=="entry-3499" && !result.legacyWindowed)
    }
    @Test fun exactChildMembershipAndImmutableLedgerCancellation() {
        check(FilesystemPaginationPolicy.immediateChild("$path/file",path))
        check(!FilesystemPaginationPolicy.immediateChild("$path/folder/file",path))
        check(!FilesystemPaginationPolicy.immediateChild("/different/file",path))
        check(FilesystemPaginationPolicy.immediateChild("rclone://drive/root/%20a%20","rclone://drive/root"))
        check(!FilesystemPaginationPolicy.immediateChild("rclone://drive/root/a%2Fb","rclone://drive/root"))
        check(!FilesystemPaginationPolicy.immediateChild("rclone://other/root/a","rclone://drive/root"))
        val first=FilesystemBrowserEntry("$path/a","a",FilesystemEntryKind.File)
        val ledger=requireNotNull(LegacyDirectoryLedger.empty().append(listOf(first)) {})
        check(ledger.append(listOf(first.copy(path="/sdcard/a"))) {}==null)
        check(runCatching { ledger.append(listOf(first.copy(path="$path/b"))) { error("cancelled") } }.isFailure)
        check(ledger.size==1 && ledger.append(listOf(first.copy(path="$path/b"))) {}?.size==2)
        val bad=first.copy(path="/other/a")
        val p=FilesystemPaginationPolicy.Page(1,null,path,2)
        val s=FilesystemBrowserUiState()
        check(FilesystemPaginationPolicy.admitWindow(s,p,0,false,FilesystemPaginationPolicy.windowPlan(s,0,false,false),listOf(bad)).window==null)
    }
    @Test fun protocolVersionCannotChangeOnContinuation() {
        val v1 = page(500,1,501,"").copy(version=1)
        val summary = "Listed 1 of 501 entries in $path."
        fun read(metadata: StructuredDirectoryPage?, previous: Int, resolved: String?) =
            FilesystemPaginationPolicy.readPage(500,1,summary,501,path,true,"snap",null,resolved,metadata,"",previous)
        check(read(null,0,path)?.version == 0)
        check(read(null,0,null)==null)
        check(read(null,0,"/changed")==null)
        check(read(null,1,path)==null)
        check(read(v1,0,null)==null)
        check(read(v1,1,path)?.version==1)
        check(read(v1,2,path)==null)
    }
}
