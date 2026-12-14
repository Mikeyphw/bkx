package com.mikeyphw.bkx.android.feature.home
import org.junit.Test
class StorageDirectoryViewTest {
    @Test fun literalSearchAndPagination() = StorageDirectoryViewBehaviorCases.literalSearchAndPagination()
    @Test fun orderingAndFilters() = StorageDirectoryViewBehaviorCases.orderingAndFilters()
    @Test fun staleStateAndScrollIsolation() = StorageDirectoryViewBehaviorCases.staleStateAndScrollIsolation()
}
