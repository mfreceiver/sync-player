package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.model.BrowseItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowseListRetentionTest {
    private val rows = listOf(
        BrowseItem(1L, "a.mp4", "lib/a.mp4", false),
        BrowseItem(2L, "b.mp4", "lib/b.mp4", false),
    )
    private val retention = BrowseListRetention()

    @Test
    fun nothingIsRetainedBeforeAnActionableListWasShown() {
        assertNull(retention.retainedItems("lib", BrowserViewModel.BrowseMode.DIRECTORY))
    }

    @Test
    fun loadingAndEmptySnapshotsNeverReplaceTheLastActionableList() {
        retention.record(
            BrowserContentCoordinator.BrowseItemsSnapshot(items = rows, folder = "lib", ready = true),
        )
        retention.record(BrowserContentCoordinator.BrowseItemsSnapshot(folder = "lib"))
        retention.record(
            BrowserContentCoordinator.BrowseItemsSnapshot(folder = "lib", ready = true),
        )
        assertEquals(rows, retention.retainedItems("lib", BrowserViewModel.BrowseMode.DIRECTORY))
    }

    @Test
    fun rowsAreRetainedForTheSameFolderAndBrowseModeOnly() {
        retention.record(
            BrowserContentCoordinator.BrowseItemsSnapshot(items = rows, folder = "lib", ready = true),
        )
        assertNull(retention.retainedItems("lib/sub", BrowserViewModel.BrowseMode.DIRECTORY))
        assertNull(retention.retainedItems("lib", BrowserViewModel.BrowseMode.FILE))
        assertEquals(rows, retention.retainedItems("lib", BrowserViewModel.BrowseMode.DIRECTORY))
    }
}
