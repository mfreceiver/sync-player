package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.model.BrowseItem

/**
 * Remembers the last actionable list the user saw, so a same-folder transition keeps those
 * rows on screen under the lightweight refresh indicator instead of flashing the centered
 * spinner. Covered transitions: the filter/sort debounce window, a snapshot that drops back to
 * `ready == false` on resume, and returning to the browser from another destination.
 *
 * Scope is the same folder AND browse mode only. A folder/mode switch still gets the spinner,
 * so the previous location's rows are never drawn under the new title
 * (BrowserContentStateTest: "a folder switch never shows a stale folder's content").
 * Filters are deliberately not part of the key: they are the transition this covers. The
 * caller must keep retained rows non-interactive because they may not match the live filter.
 */
internal class BrowseListRetention {
    private var lastActionable: BrowserContentCoordinator.BrowseItemsSnapshot? = null

    /** Stores [snapshot] when it is a ready, non-empty list. Loading and empty results never replace it. */
    fun record(snapshot: BrowserContentCoordinator.BrowseItemsSnapshot) {
        if (snapshot.ready && snapshot.items.isNotEmpty()) lastActionable = snapshot
    }

    /**
     * Rows to keep on screen for [folder] in [browseMode], or `null` when nothing matching was
     * recorded. Empty results are never retained: an empty "content" list is a blank screen, so
     * those transitions keep resolving to the real status state.
     */
    fun retainedItems(
        folder: String,
        browseMode: BrowserViewModel.BrowseMode,
    ): List<BrowseItem>? {
        val snapshot = lastActionable ?: return null
        if (!snapshot.ready || snapshot.folder != folder || snapshot.browseMode != browseMode) return null
        return snapshot.items.ifEmpty { null }
    }
}
