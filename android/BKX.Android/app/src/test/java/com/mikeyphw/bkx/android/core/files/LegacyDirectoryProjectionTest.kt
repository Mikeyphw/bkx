package com.mikeyphw.bkx.android.core.files

import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CancellationException

class LegacyDirectoryProjectionTest {
    private val path="/storage/emulated/0/legacy"
    private fun criteria(query: String="", sort: String="Size", descending: Boolean=true) = DirectoryProjectionCriteria(query,"All",sort,descending,false,emptySet(),null,null,null,null)
    private fun row(i: Int) = FilesystemBrowserEntry("$path/file-${i.toString().padStart(6,'0')}","file-${i.toString().padStart(6,'0')}",FilesystemEntryKind.File,i.toLong(),1)
    @Test fun allLegacyPagesAreAdmittedAndGloballyProjectedWithBoundedWindows() {
        val directory=Files.createTempDirectory("bkx-legacy-index-test").toFile()
        try { LegacyDirectoryProjection(directory,criteria()).use { index ->
            val total=52003; val limit=FilesystemPaginationPolicy.LEGACY_PROJECTION_PAGE_SIZE
            var state=FilesystemBrowserUiState(open=true,target=FilesystemSelectionTarget.BackupSource,currentPath=path,requestId="r",listingPageSize=limit,listingSnapshotId="snap")
            for(offset in 0 until total step limit) {
                val rows=(offset until minOf(total,offset+limit)).map(::row)
                val text="Listed ${rows.size} of $total entries in $path."+if(offset+rows.size<total) " More entries are available." else ""
                val page=requireNotNull(FilesystemPaginationPolicy.readPage(offset,rows.size,text,state.listingTotal,path,true,"snap",null,
                    state.listingResolvedPath,null,previousVersion=state.listingVersion.takeIf{offset!=0},pageSize=limit))
                val plan=FilesystemPaginationPolicy.windowPlan(state,offset,offset!=0,false)
                val window=requireNotNull(FilesystemPaginationPolicy.admitWindow(state,page,offset,offset!=0,plan,rows,trackLegacyIdentities=false).window)
                check(window.entries.size<=limit)
                index.append(rows){}
                state=state.copy(entries=emptyList(),listedPath=path,listingTotal=total,listingResolvedPath=page.resolvedPath,nextOffset=page.nextOffset,
                    listingVersion=page.version,listingRevision=offset.toLong(),windowPageCount=window.plan.count)
                check(state.nextPageRequest()?.offset==page.nextOffset)
            }
            var page=index.finish{}; var seen=0
            while(true){ check(page.total==total && page.entries.size<=500)
                for(r in page.entries){check(r.sizeBytes==(total-1-seen).toLong());seen++}
                val next=page.next?:break; check(next==seen);page=index.page(next){}
            }
            check(seen==total && index.page(0){}.entries.first().sizeBytes==(total-1).toLong())
            check(directory.listFiles().orEmpty().isEmpty())
        } } finally { directory.deleteRecursively() }
    }
    @Test fun excludedDuplicatesAreRejectedAcrossRawPagesAndCancellationNeverPublishes() {
        val directory=Files.createTempDirectory("bkx-legacy-index-test").toFile()
        try {
            LegacyDirectoryProjection(directory,criteria("no match")).use { index ->
                index.append(emptyList(),listOf(row(1))){}
                check(runCatching{ index.append(emptyList(),listOf(row(1))){} }.isFailure)
            }
            LegacyDirectoryProjection(directory,criteria()).use { index ->
                repeat(20){ p->index.append((p*64 until (p+1)*64).map(::row)){} }
                var steps=0
                check(runCatching{ index.finish{ if(++steps>100)throw CancellationException("superseded") } }.exceptionOrNull() is CancellationException)
                check(runCatching{ index.page(0){} }.isFailure)
            }
            check(directory.listFiles().orEmpty().isEmpty())
        } finally {directory.deleteRecursively()}
    }
    @Test fun projectedLocalOffsetsAreAdaptiveAndReplayable() {
        val directory=Files.createTempDirectory("bkx-legacy-index-test").toFile(); var now=0L
        try { LegacyDirectoryProjection(directory,criteria(sort="Name",descending=false)){now}.use{index->
            repeat(2){ p-> index.append((p*64 until (p+1)*64).map{ i->
                val name="${i.toString().padStart(4,'0')}-"+"a".repeat(4000); FilesystemBrowserEntry("$path/$name",name,FilesystemEntryKind.File)
            }){} }
            val page=index.finish{};check(page.next!=null && page.entries.size<64)
            now=240_000_000_000L;val second=index.page(page.next!!){};check(second.entries.first().name.startsWith(page.next!!.toString().padStart(4,'0')))
            now=480_000_000_000L;check(index.page(0){}.entries==page.entries)
            now+=301_000_000_000L;check(runCatching{index.page(0){}}.isFailure)
        } }finally{directory.deleteRecursively()}
    }
    @Test fun rawRejectedRowsCannotHideMalformedMembershipOrDuplicates() {
        val state=FilesystemBrowserUiState(); val page=FilesystemPaginationPolicy.Page(2,null,path,1)
        val plan=FilesystemPaginationPolicy.windowPlan(state,0,false,false)
        check(FilesystemPaginationPolicy.admitWindow(state,page,0,false,plan,emptyList(),identityRows=listOf(row(1),row(1))).window==null)
        check(FilesystemPaginationPolicy.admitWindow(state,page,0,false,plan,emptyList(),identityRows=listOf(row(1).copy(path="$path/.."))).window==null)
    }
}
