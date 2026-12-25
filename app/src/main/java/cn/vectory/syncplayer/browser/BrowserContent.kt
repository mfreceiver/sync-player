package cn.vectory.syncplayer.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FilterAltOff
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.ui.components.FileStatusIcon
import cn.vectory.syncplayer.ui.components.FolderIcon
import cn.vectory.syncplayer.ui.components.gridVerticalScrollbar
import cn.vectory.syncplayer.ui.components.staggeredGridVerticalScrollbar
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.components.verticalScrollbar
import cn.vectory.syncplayer.ui.util.buildImageMetadataLine
import cn.vectory.syncplayer.ui.util.buildMetadataLineWithoutExtension
import cn.vectory.syncplayer.ui.util.isImageFile
import cn.vectory.syncplayer.ui.util.isVideoFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlin.math.abs

/**
 * Content area of the browser screen. Dispatches to the list / grid / staggered
 * grid composable based on [viewMode]. Each branch owns its own scroll state and
 * wires a [BrowseScrollTracker] for cross-folder scroll-position memory and
 * return-focus centering.
 *
 * Callbacks are kept as stable primitives / lambdas so this composable can be
 * skipped when only the scroll state changes.
 *
 * Non-content states are shared by all three layouts.
 */
internal enum class BrowserContentState { Loading, Content, EmptyLibrary, EmptyFolder, FilteredEmpty, Error }

internal fun resolveBrowserContentState(
    folder: String,
    browseItemsFolder: String,
    itemCount: Int,
    firstRunState: FirstRunState?,
    filterActive: Boolean,
    hiddenByFilterCount: Int,
    hasError: Boolean,
): BrowserContentState = when {
    itemCount > 0 && browseItemsFolder == folder -> BrowserContentState.Content
    hasError -> BrowserContentState.Error
    firstRunState == null || browseItemsFolder != folder -> BrowserContentState.Loading
    filterActive && hiddenByFilterCount > 0 -> BrowserContentState.FilteredEmpty
    folder.isEmpty() && firstRunState != FirstRunState.READY -> BrowserContentState.EmptyLibrary
    // The root's initial folder stamp is already "". READY proves media exists but
    // does not prove the debounced browse query has delivered its first result.
    folder.isEmpty() && hiddenByFilterCount == 0 -> BrowserContentState.Loading
    else -> BrowserContentState.EmptyFolder
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BrowserContent(
    viewMode: BrowserViewModel.ViewMode,
    browseMode: BrowserViewModel.BrowseMode = BrowserViewModel.BrowseMode.DIRECTORY,
    browseItems: List<BrowseItem>,
    folder: String,
    browseItemsFolder: String,
    gridColumns: Int,
    contentPadding: PaddingValues,
    onFolderClick: (String) -> Unit,
    onFolderLongClick: (BrowseItem) -> Unit,
    onFileOpenVideo: (BrowseItem) -> Unit,
    onFileOpenImage: (BrowseItem) -> Unit,
    onCannotPlay: () -> Unit,
    onFileLongClick: (BrowseItem) -> Unit,
    onSaveScrollPosition: (String, Int, Int) -> Unit,
    onGetScrollPosition: (String) -> Pair<Int, Int>?,
    pendingReturnFocus: ReturnFocusTarget? = null,
    onResolveReturnFocusIndex: (List<BrowseItem>, ReturnFocusTarget) -> Int? = { _, _ -> null },
    onConsumeReturnFocus: (String) -> Unit = {},
    contentState: BrowserContentState = BrowserContentState.Content,
    onClearFilters: () -> Unit = {},
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    // Keep the scroll tracker alive while a status replaces the list. Otherwise
    // navigating into an empty/loading folder disposes it before it can save the
    // previous folder's offset.
    val gridState = rememberLazyGridState()
    val staggeredState = rememberLazyStaggeredGridState()
    val listState = rememberLazyListState()
    val latestBrowseItemsState = rememberUpdatedState(browseItems)
    val latestResolveReturnIndexState = rememberUpdatedState(onResolveReturnFocusIndex)
    val latestConsumeReturnFocusState = rememberUpdatedState(onConsumeReturnFocus)
    val resolveReturnTarget: (ReturnFocusTarget) -> ResolvedReturnTarget? = { target ->
        val items = latestBrowseItemsState.value
        val index = latestResolveReturnIndexState.value(items, target)
        index?.let { idx ->
            items.getOrNull(idx)?.let { item ->
                ResolvedReturnTarget(index = idx, key = item.relativePath)
            }
        }
    }
    key(viewMode, browseMode) {
        when (viewMode) {
            BrowserViewModel.ViewMode.GRID -> BrowseScrollTracker(
                folder = folder,
                browseItemsFolder = browseItemsFolder,
                browseItemsNotEmpty = browseItems.isNotEmpty(),
                contentState = contentState,
                pendingReturnFocus = pendingReturnFocus,
                currentScrollPosition = { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset },
                saveScrollPosition = onSaveScrollPosition,
                getSavedScrollPosition = onGetScrollPosition,
                scrollToPosition = { i, o -> gridState.scrollToItem(i, o) },
                centerReturnTarget = { target ->
                    centerLazyItem(
                        LazyCenterDriver(
                            resolveTarget = { resolveReturnTarget(target) },
                            readGeometry = { resolved ->
                                val info = gridState.layoutInfo
                                val item = info.visibleItemsInfo.firstOrNull { it.key == resolved.key }
                                LazyViewportGeometry(
                                    info.viewportStartOffset,
                                    info.viewportEndOffset,
                                    info.totalItemsCount,
                                    item?.offset?.y,
                                    item?.size?.height,
                                )
                            },
                            isScrollInProgress = { gridState.isScrollInProgress },
                            scrollToItem = { i, o -> gridState.scrollToItem(i, o) },
                            runScrollSession = { block ->
                                gridState.scroll(MutatePriority.Default) {
                                    block { delta -> scrollBy(delta) }
                                }
                            },
                        )
                    )
                },
                consumeReturnFocus = { requestId -> latestConsumeReturnFocusState.value(requestId) },
            )
            BrowserViewModel.ViewMode.STAGGERED_GRID -> BrowseScrollTracker(
                folder = folder,
                browseItemsFolder = browseItemsFolder,
                browseItemsNotEmpty = browseItems.isNotEmpty(),
                contentState = contentState,
                pendingReturnFocus = pendingReturnFocus,
                currentScrollPosition = {
                    staggeredState.firstVisibleItemIndex to staggeredState.firstVisibleItemScrollOffset
                },
                saveScrollPosition = onSaveScrollPosition,
                getSavedScrollPosition = onGetScrollPosition,
                scrollToPosition = { i, o -> staggeredState.scrollToItem(i, o) },
                centerReturnTarget = { target ->
                    centerLazyItem(
                        LazyCenterDriver(
                            resolveTarget = { resolveReturnTarget(target) },
                            readGeometry = { resolved ->
                                val info = staggeredState.layoutInfo
                                val item = info.visibleItemsInfo.firstOrNull { it.key == resolved.key }
                                LazyViewportGeometry(
                                    info.viewportStartOffset,
                                    info.viewportEndOffset,
                                    info.totalItemsCount,
                                    item?.offset?.y,
                                    item?.size?.height,
                                )
                            },
                            isScrollInProgress = { staggeredState.isScrollInProgress },
                            scrollToItem = { i, o -> staggeredState.scrollToItem(i, o) },
                            runScrollSession = { block ->
                                staggeredState.scroll(MutatePriority.Default) {
                                    block { delta -> scrollBy(delta) }
                                }
                            },
                        )
                    )
                },
                consumeReturnFocus = { requestId -> latestConsumeReturnFocusState.value(requestId) },
            )
            BrowserViewModel.ViewMode.LIST, BrowserViewModel.ViewMode.COMPACT_LIST -> BrowseScrollTracker(
                folder = folder,
                browseItemsFolder = browseItemsFolder,
                browseItemsNotEmpty = browseItems.isNotEmpty(),
                contentState = contentState,
                pendingReturnFocus = pendingReturnFocus,
                currentScrollPosition = { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset },
                saveScrollPosition = onSaveScrollPosition,
                getSavedScrollPosition = onGetScrollPosition,
                scrollToPosition = { i, o -> listState.scrollToItem(i, o) },
                centerReturnTarget = { target ->
                    centerLazyItem(
                        LazyCenterDriver(
                            resolveTarget = { resolveReturnTarget(target) },
                            readGeometry = { resolved ->
                                val info = listState.layoutInfo
                                val item = info.visibleItemsInfo.firstOrNull { it.key == resolved.key }
                                LazyViewportGeometry(
                                    info.viewportStartOffset,
                                    info.viewportEndOffset,
                                    info.totalItemsCount,
                                    item?.offset,
                                    item?.size,
                                )
                            },
                            isScrollInProgress = { listState.isScrollInProgress },
                            scrollToItem = { i, o -> listState.scrollToItem(i, o) },
                            runScrollSession = { block ->
                                listState.scroll(MutatePriority.Default) {
                                    block { delta -> scrollBy(delta) }
                                }
                            },
                        )
                    )
                },
                consumeReturnFocus = { requestId -> latestConsumeReturnFocusState.value(requestId) },
            )
        }
    }
    if (contentState != BrowserContentState.Content) {
        Box(
            modifier = modifier.fillMaxSize().padding(contentPadding).padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            BrowserStatusContent(contentState, onClearFilters, onRetry)
        }
        return
    }
    when (viewMode) {
        BrowserViewModel.ViewMode.GRID -> GridContent(
            gridState = gridState,
            browseItems = browseItems,
            folder = folder,
            browseItemsFolder = browseItemsFolder,
            gridColumns = gridColumns,
            contentPadding = contentPadding,
            onFolderClick = onFolderClick,
            onFolderLongClick = onFolderLongClick,
            onFileOpenVideo = onFileOpenVideo,
            onFileOpenImage = onFileOpenImage,
            onCannotPlay = onCannotPlay,
            onFileLongClick = onFileLongClick,
            onSaveScrollPosition = onSaveScrollPosition,
            onGetScrollPosition = onGetScrollPosition,
            modifier = modifier
        )
        BrowserViewModel.ViewMode.STAGGERED_GRID -> StaggeredContent(
            staggeredState = staggeredState,
            browseItems = browseItems,
            folder = folder,
            browseItemsFolder = browseItemsFolder,
            gridColumns = gridColumns,
            contentPadding = contentPadding,
            onFolderClick = onFolderClick,
            onFolderLongClick = onFolderLongClick,
            onFileOpenVideo = onFileOpenVideo,
            onFileOpenImage = onFileOpenImage,
            onCannotPlay = onCannotPlay,
            onFileLongClick = onFileLongClick,
            onSaveScrollPosition = onSaveScrollPosition,
            onGetScrollPosition = onGetScrollPosition,
            modifier = modifier
        )
        BrowserViewModel.ViewMode.LIST, BrowserViewModel.ViewMode.COMPACT_LIST -> ListContent(
            compact = viewMode == BrowserViewModel.ViewMode.COMPACT_LIST,
            listState = listState,
            browseItems = browseItems,
            folder = folder,
            browseItemsFolder = browseItemsFolder,
            contentPadding = contentPadding,
            onFolderClick = onFolderClick,
            onFolderLongClick = onFolderLongClick,
            onFileOpenVideo = onFileOpenVideo,
            onFileOpenImage = onFileOpenImage,
            onCannotPlay = onCannotPlay,
            onFileLongClick = onFileLongClick,
            onSaveScrollPosition = onSaveScrollPosition,
            onGetScrollPosition = onGetScrollPosition,
            modifier = modifier
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridContent(
    gridState: LazyGridState,
    browseItems: List<BrowseItem>,
    folder: String,
    browseItemsFolder: String,
    gridColumns: Int,
    contentPadding: PaddingValues,
    onFolderClick: (String) -> Unit,
    onFolderLongClick: (BrowseItem) -> Unit,
    onFileOpenVideo: (BrowseItem) -> Unit,
    onFileOpenImage: (BrowseItem) -> Unit,
    onCannotPlay: () -> Unit,
    onFileLongClick: (BrowseItem) -> Unit,
    onSaveScrollPosition: (String, Int, Int) -> Unit,
    onGetScrollPosition: (String) -> Pair<Int, Int>?,
    modifier: Modifier
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(gridColumns),
        state = gridState,
        modifier = modifier
            .fillMaxSize()
            .gridVerticalScrollbar(gridState),
        contentPadding = browseGridPadding(contentPadding, LocalLayoutDirection.current),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(
            items = browseItems,
            key = { it.relativePath }
        ) { item ->
            if (item.isDirectory) {
                FolderGridItem(
                    folderName = item.name,
                    isSyncBaseDir = item.isSyncBaseDir,
                    onClick = { onFolderClick(item.relativePath) },
                    onLongClick = { onFolderLongClick(item) },
                    videoItemIds = item.videoItemIds,
                    gridDensity = when {
                        gridColumns <= 2 -> 3
                        else -> 2
                    },
                    descendantCount = item.descendantCount
                )
            } else {
                SelectableFile(item, { onFileLongClick(item) }, grid = true) { toggle, selecting, itemModifier ->
                    VideoGridItem(
                        videoItemId = item.videoItemId,
                        fileName = item.name,
                        duration = item.duration,
                        width = item.width,
                        height = item.height,
                        playbackPosition = item.playbackPosition,
                        playbackDuration = item.playbackDuration,
                        isCompleted = item.isCompleted,
                        isTrashed = item.isTrashed,
                        isVideo = isVideoFile(item.name),
                        isImage = isImageFile(item.name),
                        modifier = itemModifier,
                        onClick = {
                            if (selecting) toggle() else when {
                                isVideoFile(item.name) -> {
                                    onSaveScrollPosition(folder, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset)
                                    onFileOpenVideo(item)
                                }
                                isImageFile(item.name) -> {
                                    onSaveScrollPosition(folder, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset)
                                    onFileOpenImage(item)
                                }
                                else -> onCannotPlay()
                            }
                        },
                        onLongClick = toggle
                    )
                }
            }
        }

    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StaggeredContent(
    staggeredState: LazyStaggeredGridState,
    browseItems: List<BrowseItem>,
    folder: String,
    browseItemsFolder: String,
    gridColumns: Int,
    contentPadding: PaddingValues,
    onFolderClick: (String) -> Unit,
    onFolderLongClick: (BrowseItem) -> Unit,
    onFileOpenVideo: (BrowseItem) -> Unit,
    onFileOpenImage: (BrowseItem) -> Unit,
    onCannotPlay: () -> Unit,
    onFileLongClick: (BrowseItem) -> Unit,
    onSaveScrollPosition: (String, Int, Int) -> Unit,
    onGetScrollPosition: (String) -> Pair<Int, Int>?,
    modifier: Modifier
) {
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Fixed(gridColumns),
        state = staggeredState,
        modifier = modifier
            .fillMaxSize()
            .staggeredGridVerticalScrollbar(staggeredState),
        contentPadding = browseGridPadding(contentPadding, LocalLayoutDirection.current),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalItemSpacing = 8.dp
    ) {
        items(items = browseItems, key = { it.relativePath }) { item ->
            if (item.isDirectory) {
                FolderGridItem(
                    folderName = item.name,
                    isSyncBaseDir = item.isSyncBaseDir,
                    onClick = { onFolderClick(item.relativePath) },
                    onLongClick = { onFolderLongClick(item) },
                    videoItemIds = item.videoItemIds,
                    gridDensity = when { gridColumns <= 2 -> 3 else -> 2 },
                    descendantCount = item.descendantCount
                )
            } else {
                SelectableFile(item, { onFileLongClick(item) }, grid = true) { toggle, selecting, itemModifier ->
                    VideoGridItem(
                        videoItemId = item.videoItemId,
                        fileName = item.name,
                        duration = item.duration,
                        width = item.width,
                        height = item.height,
                        playbackPosition = item.playbackPosition,
                        playbackDuration = item.playbackDuration,
                        isCompleted = item.isCompleted,
                        isTrashed = item.isTrashed,
                        isVideo = isVideoFile(item.name),
                        isImage = isImageFile(item.name),
                        staggeredMode = true,
                        modifier = itemModifier,
                        onClick = {
                            if (!selecting) onSaveScrollPosition(
                                folder, staggeredState.firstVisibleItemIndex,
                                staggeredState.firstVisibleItemScrollOffset,
                            )
                            if (selecting) toggle() else when {
                                isVideoFile(item.name) -> onFileOpenVideo(item)
                                isImageFile(item.name) -> onFileOpenImage(item)
                                else -> onCannotPlay()
                            }
                        },
                        onLongClick = toggle
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListContent(
    compact: Boolean,
    listState: LazyListState,
    browseItems: List<BrowseItem>,
    folder: String,
    browseItemsFolder: String,
    contentPadding: PaddingValues,
    onFolderClick: (String) -> Unit,
    onFolderLongClick: (BrowseItem) -> Unit,
    onFileOpenVideo: (BrowseItem) -> Unit,
    onFileOpenImage: (BrowseItem) -> Unit,
    onCannotPlay: () -> Unit,
    onFileLongClick: (BrowseItem) -> Unit,
    onSaveScrollPosition: (String, Int, Int) -> Unit,
    onGetScrollPosition: (String) -> Pair<Int, Int>?,
    modifier: Modifier
) {
    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxSize()
            .verticalScrollbar(listState),
        contentPadding = contentPadding,
    ) {
        items(
            items = browseItems,
            key = { it.relativePath }
        ) { item ->
            if (item.isDirectory) {
                FolderItem(
                    compact = compact,
                    item = item,
                    onClick = { onFolderClick(item.relativePath) },
                    onLongClick = { onFolderLongClick(item) }
                )
            } else {
                SelectableFile(item, { onFileLongClick(item) }, grid = false) { toggle, selecting, itemModifier ->
                    FileItem(
                        compact = compact,
                        item = item,
                        modifier = itemModifier,
                        onClick = {
                            if (selecting) toggle() else when {
                                isVideoFile(item.name) -> {
                                    onSaveScrollPosition(folder, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                                    onFileOpenVideo(item)
                                }
                                isImageFile(item.name) -> {
                                    onSaveScrollPosition(folder, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                                    onFileOpenImage(item)
                                }
                                else -> onCannotPlay()
                            }
                        },
                        onLongClick = toggle
                    )
                }
            }
        }

    }
}

private const val MAX_CENTER_ADJUST_ROUNDS = 2
private const val CENTER_SCROLL_TOLERANCE_PX = 1f

internal data class ResolvedReturnTarget(
    val index: Int,
    val key: String,
)

internal enum class CenterItemOutcome {
    Centered,
    UserInterrupted,
    TargetUnavailable,
}

internal data class LazyViewportGeometry(
    val viewportStartOffset: Int,
    val viewportEndOffset: Int,
    val totalItemsCount: Int,
    val targetTopOffset: Int?,
    val targetHeight: Int?,
) {
    val hasValidViewport: Boolean
        get() = (viewportEndOffset - viewportStartOffset) > 0 && totalItemsCount > 0
}

internal data class LazyCenterDriver(
    val resolveTarget: () -> ResolvedReturnTarget?,
    val readGeometry: (ResolvedReturnTarget) -> LazyViewportGeometry,
    val isScrollInProgress: () -> Boolean,
    val scrollToItem: suspend (Int, Int) -> Unit,
    val runScrollSession: suspend (block: suspend (scrollBy: (Float) -> Float) -> Unit) -> Unit,
    val awaitNextFrame: suspend () -> Unit = { withFrameNanos { } },
) {
    private sealed interface ReadyState {
        data class Ready(val target: ResolvedReturnTarget, val geometry: LazyViewportGeometry) : ReadyState
        data object Unavailable : ReadyState
        data object UserInterrupted : ReadyState
    }

    private sealed interface AdjustResult {
        data class Finished(val outcome: CenterItemOutcome) : AdjustResult
        data class TargetOffscreen(val target: ResolvedReturnTarget) : AdjustResult
    }

    suspend fun center(): CenterItemOutcome {
        var outcome: CenterItemOutcome? = if (isScrollInProgress()) CenterItemOutcome.UserInterrupted else null
        var ready = if (outcome == null) awaitReadyTarget() else ReadyState.UserInterrupted
        var pass = 0
        while (outcome == null && pass < MAX_CENTER_ADJUST_ROUNDS) {
            val visible = if (ready is ReadyState.Ready) ensureTargetVisible(ready.target, ready.geometry) else ready
            when (visible) {
                ReadyState.UserInterrupted -> outcome = CenterItemOutcome.UserInterrupted
                ReadyState.Unavailable -> outcome = CenterItemOutcome.TargetUnavailable
                is ReadyState.Ready -> when (val result = adjustTargetToCenter()) {
                    is AdjustResult.Finished -> outcome = result.outcome
                    is AdjustResult.TargetOffscreen -> {
                        ready = ReadyState.Ready(result.target, readGeometry(result.target))
                        pass++
                    }
                }
            }
        }
        return outcome ?: CenterItemOutcome.Centered
    }

    private suspend fun awaitReadyTarget(): ReadyState {
        var result: ReadyState = ReadyState.Unavailable
        snapshotFlow {
            val scrolling = isScrollInProgress()
            val resolved = resolveTarget()
            val geometry = resolved?.let(readGeometry)
            Triple(scrolling, resolved, geometry)
        }.first { (scrolling, resolved, geometry) ->
            when {
                scrolling -> {
                    result = ReadyState.UserInterrupted
                    true
                }
                resolved == null -> {
                    result = ReadyState.Unavailable
                    true
                }
                geometry != null && geometry.hasValidViewport && resolved.index < geometry.totalItemsCount -> {
                    result = ReadyState.Ready(resolved, geometry)
                    true
                }
                else -> false
            }
        }
        return result
    }

    private suspend fun ensureTargetVisible(
        initialTarget: ResolvedReturnTarget,
        initialGeo: LazyViewportGeometry,
    ): ReadyState {
        var current = ReadyState.Ready(initialTarget, initialGeo)
        var stop: ReadyState? = null
        var jumpedIndex = -1
        var attempts = 0
        while (stop == null && current.geometry.targetTopOffset == null && attempts < MAX_CENTER_ADJUST_ROUNDS) {
            stop = jumpIfNeeded(current.target, current.geometry, jumpedIndex)
            if (stop == null) {
                if (current.target.index < current.geometry.totalItemsCount) jumpedIndex = current.target.index
                val next = refreshReadyTarget()
                if (next == null) stop = ReadyState.Unavailable else current = next
            }
            if (stop == null && current.geometry.targetTopOffset == null) {
                awaitNextFrame()
                stop = if (isScrollInProgress()) ReadyState.UserInterrupted else null
                if (stop == null) {
                    val next = refreshReadyTarget()
                    if (next == null) stop = ReadyState.Unavailable else current = next
                }
            }
            attempts++
        }
        return stop ?: if (isScrollInProgress()) ReadyState.UserInterrupted else current
    }

    private fun refreshReadyTarget(): ReadyState.Ready? {
        val refreshed = resolveTarget() ?: return null
        return ReadyState.Ready(refreshed, readGeometry(refreshed))
    }

    private suspend fun jumpIfNeeded(
        target: ResolvedReturnTarget,
        geo: LazyViewportGeometry,
        jumpedIndex: Int,
    ): ReadyState? {
        if (isScrollInProgress()) return ReadyState.UserInterrupted
        if (target.index == jumpedIndex || target.index >= geo.totalItemsCount) return null
        return try {
            scrollToItem(target.index, 0)
            null
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            ReadyState.UserInterrupted
        }
    }

    private suspend fun adjustTargetToCenter(): AdjustResult {
        var result: AdjustResult = AdjustResult.Finished(CenterItemOutcome.Centered)
        try {
            runScrollSession { scrollBy ->
                var round = 0
                var done = false
                while (round < MAX_CENTER_ADJUST_ROUNDS && !done) {
                    val resolved = resolveTarget()
                    if (resolved == null) {
                        result = AdjustResult.Finished(CenterItemOutcome.TargetUnavailable)
                        done = true
                    } else {
                        val delta = computeDeltaFor(resolved)
                        if (delta == null) {
                            result = AdjustResult.TargetOffscreen(resolved)
                            done = true
                        } else if (abs(delta) < CENTER_SCROLL_TOLERANCE_PX) {
                            done = true
                        } else {
                            val consumed = scrollBy(delta)
                            if (abs(consumed) < CENTER_SCROLL_TOLERANCE_PX) {
                                done = true
                            } else if (round + 1 < MAX_CENTER_ADJUST_ROUNDS) {
                                awaitNextFrame()
                            }
                        }
                    }
                    round++
                }
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            result = AdjustResult.Finished(CenterItemOutcome.UserInterrupted)
        }
        return result
    }

    private fun computeDeltaFor(resolved: ResolvedReturnTarget): Float? {
        val current = readGeometry(resolved)
        val top = current.targetTopOffset ?: return null
        val height = current.targetHeight ?: return null
        return computeCenterScrollDeltaPx(
            viewportStartOffset = current.viewportStartOffset,
            viewportEndOffset = current.viewportEndOffset,
            itemTopOffset = top,
            itemHeight = height,
        )
    }
}

internal suspend fun centerLazyItem(driver: LazyCenterDriver): CenterItemOutcome = driver.center()

internal data class BrowseScrollStep(
    val folder: String,
    val browseItemsFolder: String,
    val hasItems: Boolean,
    val contentState: BrowserContentState,
    val pendingReturnFocus: ReturnFocusTarget?,
    val currentPosition: () -> Pair<Int, Int>,
    val savePosition: (String, Int, Int) -> Unit,
    val savedPosition: (String) -> Pair<Int, Int>?,
    val scrollToPosition: suspend (Int, Int) -> Unit,
    val centerReturnTarget: suspend (ReturnFocusTarget) -> CenterItemOutcome,
    val consumeReturnFocus: (String) -> Unit,
)

/**
 * Tracks scroll position across folder navigations and coordinates with pending
 * return-focus requests so centered return positioning is never overwritten by
 * stale saved scroll positions.
 *
 * Only saves coordinates after the list has displayed content for that folder.
 * Loading and empty states leave the LazyState at its previous coordinates;
 * those coordinates must never overwrite the new folder's saved position.
 */
internal class BrowseScrollOwnership(
    var previousFolder: String,
    var coordinateOwner: String? = null,
) {
    fun enterFolder(
        folder: String,
        currentPosition: () -> Pair<Int, Int>,
        save: (String, Int, Int) -> Unit,
    ) {
        if (previousFolder == folder) return
        if (coordinateOwner == previousFolder) {
            val (index, offset) = currentPosition()
            save(previousFolder, index, offset)
        }
        previousFolder = folder
        coordinateOwner = null
    }

    suspend fun showContent(
        folder: String,
        browseItemsFolder: String,
        hasItems: Boolean,
        savedPosition: (String) -> Pair<Int, Int>?,
        scrollToPosition: suspend (Int, Int) -> Unit,
    ) {
        if (browseItemsFolder != folder || !hasItems || coordinateOwner == folder) return
        // Even with no saved position, the LazyState can still contain the previous
        // folder's offset. Reset before claiming ownership of this folder.
        val (index, offset) = savedPosition(folder) ?: (0 to 0)
        scrollToPosition(index, offset)
        coordinateOwner = folder
    }

    suspend fun sync(step: BrowseScrollStep) {
        enterFolder(step.folder, step.currentPosition, step.savePosition)
        val target = step.pendingReturnFocus
        if (target != null && handleReturnFocus(step, target)) return
        showContent(
            folder = step.folder,
            browseItemsFolder = step.browseItemsFolder,
            hasItems = step.hasItems,
            savedPosition = step.savedPosition,
            scrollToPosition = step.scrollToPosition,
        )
    }

    /**
     * Handles [target] for [step]. Returns `true` when return-focus handled or deferred
     * this step (skipping [showContent]), or `false` when [showContent] should proceed.
     *
     * Cancellation from lifecycle / view-mode / composition changes propagates without
     * consuming [target], so the replacement layout can still fulfill the request.
     */
    private suspend fun handleReturnFocus(
        step: BrowseScrollStep,
        target: ReturnFocusTarget,
    ): Boolean = when {
        target.expectedFolder != step.folder -> {
            step.consumeReturnFocus(target.requestId)
            false
        }
        step.contentState == BrowserContentState.Loading || step.browseItemsFolder != step.folder -> true
        step.contentState != BrowserContentState.Content -> {
            step.consumeReturnFocus(target.requestId)
            true
        }
        else -> {
            when (step.centerReturnTarget(target)) {
                CenterItemOutcome.Centered,
                CenterItemOutcome.UserInterrupted -> {
                    coordinateOwner = step.folder
                    val (index, offset) = step.currentPosition()
                    step.savePosition(step.folder, index, offset)
                    step.consumeReturnFocus(target.requestId)
                    true
                }
                CenterItemOutcome.TargetUnavailable -> {
                    step.consumeReturnFocus(target.requestId)
                    false
                }
            }
        }
    }
}

private val browseScrollOwnershipSaver = listSaver<BrowseScrollOwnership, String>(
    save = { listOf(it.previousFolder, it.coordinateOwner ?: "\u0000") },
    restore = { BrowseScrollOwnership(it[0], it[1].takeUnless { value -> value == "\u0000" }) },
)

@Composable
private fun BrowseScrollTracker(
    folder: String,
    browseItemsFolder: String,
    browseItemsNotEmpty: Boolean,
    contentState: BrowserContentState,
    pendingReturnFocus: ReturnFocusTarget?,
    currentScrollPosition: () -> Pair<Int, Int>,
    saveScrollPosition: (String, Int, Int) -> Unit,
    getSavedScrollPosition: (String) -> Pair<Int, Int>?,
    scrollToPosition: suspend (Int, Int) -> Unit,
    centerReturnTarget: suspend (ReturnFocusTarget) -> CenterItemOutcome,
    consumeReturnFocus: (String) -> Unit,
) {
    val ownership = rememberSaveable(saver = browseScrollOwnershipSaver) {
        BrowseScrollOwnership(folder)
    }
    DisposableEffect(ownership) {
        onDispose {
            ownership.coordinateOwner?.let { owner ->
                val (index, offset) = currentScrollPosition()
                saveScrollPosition(owner, index, offset)
            }
        }
    }
    LaunchedEffect(
        folder,
        browseItemsFolder,
        browseItemsNotEmpty,
        contentState,
        pendingReturnFocus?.requestId,
    ) {
        ownership.sync(
            BrowseScrollStep(
                folder = folder,
                browseItemsFolder = browseItemsFolder,
                hasItems = browseItemsNotEmpty,
                contentState = contentState,
                pendingReturnFocus = pendingReturnFocus,
                currentPosition = currentScrollPosition,
                savePosition = saveScrollPosition,
                savedPosition = getSavedScrollPosition,
                scrollToPosition = scrollToPosition,
                centerReturnTarget = centerReturnTarget,
                consumeReturnFocus = consumeReturnFocus,
            )
        )
    }
}

@Composable
private fun BrowserStatusContent(
    state: BrowserContentState,
    onClearFilters: () -> Unit,
    onRetry: () -> Unit,
) {
    if (state == BrowserContentState.Loading) {
        CircularProgressIndicator(modifier = Modifier.size(40.dp))
        return
    }
    val (icon, title, description) = when (state) {
        BrowserContentState.EmptyLibrary -> Triple(Icons.Default.VideoLibrary, R.string.browser_empty_library, R.string.browser_empty_library_detail)
        BrowserContentState.EmptyFolder -> Triple(Icons.Default.FolderOpen, R.string.browser_empty_folder, R.string.browser_empty_folder_detail)
        BrowserContentState.FilteredEmpty -> Triple(Icons.Default.FilterAltOff, R.string.browser_empty_filtered, R.string.browser_empty_filtered_detail)
        BrowserContentState.Error -> Triple(Icons.Default.ErrorOutline, R.string.browser_empty_error, R.string.browser_empty_error_detail)
        else -> return
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(48.dp)
        )
        Text(
            text = stringResource(title),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        when (state) {
            BrowserContentState.FilteredEmpty -> TextButton(onClick = onClearFilters) {
                Text(stringResource(R.string.browser_empty_clear_filters))
            }
            BrowserContentState.Error -> TextButton(onClick = onRetry) {
                Text(stringResource(R.string.browser_empty_retry))
            }
            else -> Unit
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderItem(
    compact: Boolean = false,
    item: BrowseItem,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .glassSurface(GlassRole.Card, GlassTokens.cardRadius)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 2.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FolderIcon(
            isSyncBaseDir = item.isSyncBaseDir,
            modifier = Modifier.size(if (compact) 32.dp else 40.dp)
        )

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            // U2b-1: LIST form gets the same "(N)" descendant-count suffix as GRID/STAGGERED,
            // via the shared [folderNameLabel] builder (zero count hidden, single-line ellipsis).
            Text(
                text = folderNameLabel(item.name, item.descendantCount),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val infoText = buildString {
                if (item.videoCount > 0) {
                    append(stringResource(R.string.browser_video_count, item.videoCount))
                    if (item.playedCount > 0) append(" · ${stringResource(R.string.browser_played_count, item.playedCount)}")
                    if (item.trashedCount > 0) append(" · ${stringResource(R.string.browser_trashed_count, item.trashedCount)}")
                }
            }
            if (!compact) Spacer(Modifier.height(2.dp))
            if (!compact) Text(
                text = infoText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileItem(
    compact: Boolean = false,
    item: BrowseItem,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .glassSurface(GlassRole.Card, GlassTokens.cardRadius)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 2.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Thumbnail(
            videoItemId = item.videoItemId,
            isVideo = isVideoFile(item.name),
            isImage = isImageFile(item.name),
            modifier = Modifier
                .size(if (compact) 32.dp else 40.dp)
                .clip(RoundedCornerShape(4.dp))
        )

        Spacer(Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = item.name.substringBeforeLast('.'),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            val metadataPrefix = if (isImageFile(item.name)) {
                buildImageMetadataLine(
                    width = item.width,
                    height = item.height,
                    dateTaken = item.dateTaken,
                    fileSize = item.fileSize
                )
            } else {
                buildMetadataLineWithoutExtension(
                    duration = item.duration,
                    width = item.width,
                    height = item.height,
                    bitrate = item.bitrate,
                    hasGainAdjusted = item.hasGainAdjusted
                )
            }
            val extension = item.name.substringAfterLast('.', "").uppercase()
            val hasContent = metadataPrefix.isNotEmpty() || extension.isNotEmpty()
            if (hasContent && !compact) {
                val metaStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (metadataPrefix.isNotEmpty()) {
                        Text(text = metadataPrefix, style = metaStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (extension.isNotEmpty()) {
                        if (metadataPrefix.isNotEmpty()) Text(" · ", style = metaStyle)
                        Text(extension, style = metaStyle, maxLines = 1)
                    }
                }
            }
        }

        FileStatusIcon(
            isCompleted = item.isCompleted,
            isTrashed = item.isTrashed,
            playbackPosition = item.playbackPosition,
            playbackDuration = item.playbackDuration
        )
    }
}

internal fun browseGridPadding(insets: PaddingValues, direction: LayoutDirection): PaddingValues {
    return PaddingValues(
        start = insets.calculateStartPadding(direction) + 12.dp,
        top = insets.calculateTopPadding() + 12.dp,
        end = insets.calculateEndPadding(direction) + 12.dp,
        bottom = insets.calculateBottomPadding() + 12.dp,
    )
}
