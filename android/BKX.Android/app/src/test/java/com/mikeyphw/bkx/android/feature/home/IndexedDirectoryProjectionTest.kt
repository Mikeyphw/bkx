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
}
