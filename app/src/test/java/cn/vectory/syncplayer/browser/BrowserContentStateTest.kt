package cn.vectory.syncplayer.browser

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import cn.vectory.syncplayer.domain.model.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserContentStateTest {
    private fun state(
        folder: String = "",
        browseItemsFolder: String = folder,
        itemCount: Int = 0,
        firstRunState: FirstRunState? = FirstRunState.READY,
        filterActive: Boolean = false,
        hiddenByFilterCount: Int = 0,
        hasError: Boolean = false,
    ) = resolveBrowserContentState(
        folder, browseItemsFolder, itemCount, firstRunState,
        filterActive, hiddenByFilterCount, hasError
    )

    @Test fun `first root frame waits for a real onboarding signal and browse result`() {
        assertEquals(BrowserContentState.Loading, state(firstRunState = null))
        assertEquals(BrowserContentState.Loading, state())
        assertEquals(BrowserContentState.EmptyLibrary, state(firstRunState = FirstRunState.NEEDS_SYNC))
    }

    @Test fun `a folder switch never shows a stale folder's content or empty state`() {
        assertEquals(
            BrowserContentState.Loading,
            state(folder = "next", browseItemsFolder = "previous", itemCount = 3)
        )
        assertEquals(BrowserContentState.EmptyFolder, state(folder = "next"))
        assertEquals(BrowserContentState.Content, state(folder = "next", itemCount = 1))
    }

    @Test fun `filter including stars shows actionable empty only when it hid content`() {
        assertEquals(BrowserContentState.FilteredEmpty, state(filterActive = true, hiddenByFilterCount = 5))
        assertEquals(BrowserContentState.EmptyFolder, state(folder = "next", filterActive = true))
        assertEquals(BrowserContentState.Content, state(itemCount = 1, filterActive = true, hiddenByFilterCount = 1))
    }

    @Test fun `error state wins over an empty screen but not real content`() {
        assertEquals(BrowserContentState.Error, state(hasError = true))
        assertEquals(BrowserContentState.Content, state(itemCount = 2, hasError = true))
    }

    @Test fun `loading or filtered empty B preserves B history rather than saving A coordinates`() = runBlocking {
        for ((itemsFolder, hasItems) in listOf("A" to false, "B" to false)) {
            val saved = mutableMapOf("B" to (8 to 17))
            var visiblePosition = 50 to 23 // A's actual LazyState coordinates
            val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = "A")
            tracker.enterFolder("B", { visiblePosition }) { folder, index, offset ->
                saved[folder] = index to offset
            }
            tracker.showContent("B", itemsFolder, hasItems, saved::get) { index, offset ->
                visiblePosition = index to offset
            }
            assertEquals(null, tracker.coordinateOwner)
            tracker.enterFolder("A", { visiblePosition }) { folder, index, offset ->
                saved[folder] = index to offset
            }
            assertEquals(8 to 17, saved["B"])

            tracker.enterFolder("B", { visiblePosition }) { folder, index, offset ->
                saved[folder] = index to offset
            }
            tracker.showContent("B", "B", true, saved::get) { index, offset ->
                visiblePosition = index to offset
            }
            assertEquals("B", tracker.coordinateOwner)
            assertEquals(8 to 17, visiblePosition)
        }
    }

    @Test fun `displayed B restores then saves its own newly scrolled position on departure`() = runBlocking {
        val saved = mutableMapOf("B" to (8 to 17))
        var visiblePosition = 50 to 23
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = "A")
        tracker.enterFolder("B", { visiblePosition }) { folder, index, offset ->
            saved[folder] = index to offset
        }
        tracker.showContent("B", "B", true, saved::get) { index, offset ->
            visiblePosition = index to offset
        }
        assertEquals(8 to 17, visiblePosition)
        visiblePosition = 12 to 4
        tracker.enterFolder("A", { visiblePosition }) { folder, index, offset ->
            saved[folder] = index to offset
        }
        assertEquals(12 to 4, saved["B"])
    }

    @Test fun `fresh folder starts at top before owning a reused LazyState`() = runBlocking {
        var visiblePosition = 50 to 23
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = "A")
        tracker.enterFolder("new", { visiblePosition }) { _, _, _ -> }
        tracker.showContent("new", "new", true, { null }) { index, offset ->
            visiblePosition = index to offset
        }
        assertEquals(0 to 0, visiblePosition)
        assertEquals("new", tracker.coordinateOwner)
    }

    private fun returnTarget(folder: String, requestId: String = "req-1") = ReturnFocusTarget(
        mediaId = 10L,
        mediaKind = MediaKind.VIDEO,
        expectedFolder = folder,
        requestId = requestId,
        leftNeighborIds = LongArray(0),
        rightNeighborIds = LongArray(0),
    )

    @Test fun `return focus centers target, claims ownership, saves offset, and skips saved restore`() = runBlocking {
        val saved = mutableMapOf("A" to (1 to 10))
        var visiblePosition = 0 to 0
        var scrollRestoreCalls = 0
        var centeredMediaId: Long? = null
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)

        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "A",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = returnTarget("A", "req-center"),
                currentPosition = { visiblePosition },
                savePosition = { f, i, o -> saved[f] = i to o },
                savedPosition = saved::get,
                scrollToPosition = { _, _ -> scrollRestoreCalls++ },
                centerReturnTarget = { target ->
                    centeredMediaId = target.mediaId
                    visiblePosition = 5 to 42
                    CenterItemOutcome.Centered
                },
                consumeReturnFocus = consumed::add,
            ),
        )

        assertEquals(10L, centeredMediaId)
        assertEquals(0, scrollRestoreCalls)
        assertEquals("A", tracker.coordinateOwner)
        assertEquals(5 to 42, saved["A"])
        assertEquals(listOf("req-center"), consumed)

        // Follow-up sync after consumption must keep ownership and not jump back
        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "A",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = null,
                currentPosition = { visiblePosition },
                savePosition = { f, i, o -> saved[f] = i to o },
                savedPosition = saved::get,
                scrollToPosition = { _, _ -> scrollRestoreCalls++ },
                centerReturnTarget = { CenterItemOutcome.TargetUnavailable },
                consumeReturnFocus = consumed::add,
            ),
        )
        assertEquals(0, scrollRestoreCalls)
    }

    @Test fun `return focus waits without consuming while loading or folder snapshot is stale`() = runBlocking {
        var scrollRestoreCalls = 0
        var centerCalls = 0
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)

        val pending = returnTarget("A", "req-wait")
        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "A",
                hasItems = false,
                contentState = BrowserContentState.Loading,
                pendingReturnFocus = pending,
                currentPosition = { 0 to 0 },
                savePosition = { _, _, _ -> },
                savedPosition = { 3 to 9 },
                scrollToPosition = { _, _ -> scrollRestoreCalls++ },
                centerReturnTarget = {
                    centerCalls++
                    CenterItemOutcome.Centered
                },
                consumeReturnFocus = consumed::add,
            ),
        )
        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "old",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = pending,
                currentPosition = { 0 to 0 },
                savePosition = { _, _, _ -> },
                savedPosition = { 3 to 9 },
                scrollToPosition = { _, _ -> scrollRestoreCalls++ },
                centerReturnTarget = {
                    centerCalls++
                    CenterItemOutcome.Centered
                },
                consumeReturnFocus = consumed::add,
            ),
        )

        assertEquals(0, scrollRestoreCalls)
        assertEquals(0, centerCalls)
        assertTrue(consumed.isEmpty())
        assertEquals(null, tracker.coordinateOwner)
    }

    @Test fun `return focus consumes immediately on terminal non-content states`() = runBlocking {
        val terminalStates = listOf(
            BrowserContentState.EmptyFolder,
            BrowserContentState.FilteredEmpty,
            BrowserContentState.EmptyLibrary,
            BrowserContentState.Error,
        )
        for (terminal in terminalStates) {
            var centerCalls = 0
            var restoreCalls = 0
            val consumed = mutableListOf<String>()
            val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)
            tracker.sync(
                BrowseScrollStep(
                    folder = "A",
                    browseItemsFolder = "A",
                    hasItems = false,
                    contentState = terminal,
                    pendingReturnFocus = returnTarget("A", "req-${terminal.name}"),
                    currentPosition = { 0 to 0 },
                    savePosition = { _, _, _ -> },
                    savedPosition = { null },
                    scrollToPosition = { _, _ -> restoreCalls++ },
                    centerReturnTarget = {
                        centerCalls++
                        CenterItemOutcome.Centered
                    },
                    consumeReturnFocus = consumed::add,
                ),
            )
            assertEquals(0, centerCalls)
            assertEquals(0, restoreCalls)
            assertEquals(listOf("req-${terminal.name}"), consumed)
        }
    }

    @Test fun `mismatched expectedFolder consumes return focus and falls through to showContent`() = runBlocking {
        var visiblePosition = 0 to 0
        var centerCalls = 0
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "B", coordinateOwner = null)

        tracker.sync(
            BrowseScrollStep(
                folder = "B",
                browseItemsFolder = "B",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = returnTarget("A", "req-mismatch"),
                currentPosition = { visiblePosition },
                savePosition = { _, _, _ -> },
                savedPosition = { 4 to 15 },
                scrollToPosition = { i, o -> visiblePosition = i to o },
                centerReturnTarget = {
                    centerCalls++
                    CenterItemOutcome.Centered
                },
                consumeReturnFocus = consumed::add,
            ),
        )

        assertEquals(0, centerCalls)
        assertEquals(listOf("req-mismatch"), consumed)
        assertEquals(4 to 15, visiblePosition)
        assertEquals("B", tracker.coordinateOwner)
    }

    @Test fun `user interruption claims ownership, saves position, consumes, and skips restore`() = runBlocking {
        val saved = mutableMapOf("A" to (1 to 10))
        val visiblePosition = 9 to 33
        var scrollRestoreCalls = 0
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)

        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "A",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = returnTarget("A", "req-user"),
                currentPosition = { visiblePosition },
                savePosition = { f, i, o -> saved[f] = i to o },
                savedPosition = saved::get,
                scrollToPosition = { _, _ -> scrollRestoreCalls++ },
                centerReturnTarget = { CenterItemOutcome.UserInterrupted },
                consumeReturnFocus = consumed::add,
            ),
        )

        assertEquals("A", tracker.coordinateOwner)
        assertEquals(9 to 33, saved["A"])
        assertEquals(listOf("req-user"), consumed)
        assertEquals(0, scrollRestoreCalls)
    }

    @Test fun `target unavailable consumes return focus and falls through to showContent`() = runBlocking {
        var visiblePosition = 0 to 0
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)

        tracker.sync(
            BrowseScrollStep(
                folder = "A",
                browseItemsFolder = "A",
                hasItems = true,
                contentState = BrowserContentState.Content,
                pendingReturnFocus = returnTarget("A", "req-unavail"),
                currentPosition = { visiblePosition },
                savePosition = { _, _, _ -> },
                savedPosition = { 2 to 18 },
                scrollToPosition = { i, o -> visiblePosition = i to o },
                centerReturnTarget = { CenterItemOutcome.TargetUnavailable },
                consumeReturnFocus = consumed::add,
            ),
        )

        assertEquals(listOf("req-unavail"), consumed)
        assertEquals(2 to 18, visiblePosition)
        assertEquals("A", tracker.coordinateOwner)
    }

    @Test fun `lifecycle or viewMode cancellation propagates without consuming return focus`() = runBlocking {
        val consumed = mutableListOf<String>()
        val tracker = BrowseScrollOwnership(previousFolder = "A", coordinateOwner = null)
        var caughtCancellation = false

        try {
            tracker.sync(
                BrowseScrollStep(
                    folder = "A",
                    browseItemsFolder = "A",
                    hasItems = true,
                    contentState = BrowserContentState.Content,
                    pendingReturnFocus = returnTarget("A", "req-cancel"),
                    currentPosition = { 0 to 0 },
                    savePosition = { _, _, _ -> },
                    savedPosition = { null },
                    scrollToPosition = { _, _ -> },
                    centerReturnTarget = { throw CancellationException("viewMode switched") },
                    consumeReturnFocus = consumed::add,
                ),
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }

        assertTrue(caughtCancellation)
        assertTrue(consumed.isEmpty())
        assertEquals(null, tracker.coordinateOwner)
    }

    @Test fun `centerLazyItem re-resolves target when list shrinks during viewport wait`() = runBlocking {
        val targetState = mutableStateOf<ResolvedReturnTarget?>(
            ResolvedReturnTarget(index = 10, key = "movies/old.mp4"),
        )
        val totalItemsState = mutableStateOf(5)
        val scrolledDeltas = mutableListOf<Float>()
        val seenKeys = mutableListOf<String>()

        val outcomeDeferred = async {
            centerLazyItem(
                LazyCenterDriver(
                    resolveTarget = { targetState.value },
                    readGeometry = { resolved ->
                        seenKeys += resolved.key
                        LazyViewportGeometry(
                            viewportStartOffset = 0,
                            viewportEndOffset = 1000,
                            totalItemsCount = totalItemsState.value,
                            targetTopOffset = if (resolved.key == "movies/c.mp4") 600 else null,
                            targetHeight = if (resolved.key == "movies/c.mp4") 200 else null,
                        )
                    },
                    isScrollInProgress = { false },
                    scrollToItem = { _, _ -> },
                    runScrollSession = { block ->
                        block { delta ->
                            scrolledDeltas += delta
                            delta
                        }
                    },
                    awaitNextFrame = {},
                ),
            )
        }

        // Wait briefly for snapshotFlow collector to register, then shrink list so target moves to index 2
        kotlinx.coroutines.yield()
        Snapshot.withMutableSnapshot {
            targetState.value = ResolvedReturnTarget(index = 2, key = "movies/c.mp4")
        }
        Snapshot.sendApplyNotifications()

        assertEquals(CenterItemOutcome.Centered, outcomeDeferred.await())
        assertTrue(seenKeys.contains("movies/c.mp4"))
        assertEquals(200f, scrolledDeltas.first(), 0.001f)
    }

    @Test fun `centerLazyItem returns TargetUnavailable when list becomes empty while waiting`() = runBlocking {
        val targetState = mutableStateOf<ResolvedReturnTarget?>(
            ResolvedReturnTarget(index = 10, key = "movies/old.mp4"),
        )

        val outcomeDeferred = async {
            centerLazyItem(
                LazyCenterDriver(
                    resolveTarget = { targetState.value },
                    readGeometry = {
                        LazyViewportGeometry(
                            viewportStartOffset = 0,
                            viewportEndOffset = 1000,
                            totalItemsCount = 3,
                            targetTopOffset = null,
                            targetHeight = null,
                        )
                    },
                    isScrollInProgress = { false },
                    scrollToItem = { _, _ -> },
                    runScrollSession = { block -> block { 0f } },
                    awaitNextFrame = {},
                ),
            )
        }

        kotlinx.coroutines.yield()
        Snapshot.withMutableSnapshot {
            targetState.value = null
        }
        Snapshot.sendApplyNotifications()

        assertEquals(CenterItemOutcome.TargetUnavailable, outcomeDeferred.await())
    }

    @Test fun `centerLazyItem stops with UserInterrupted when user preempts scroll session`() = runBlocking {
        var scrollRounds = 0
        val outcome = centerLazyItem(
            LazyCenterDriver(
                resolveTarget = { ResolvedReturnTarget(index = 1, key = "movies/a.mp4") },
                readGeometry = {
                    LazyViewportGeometry(
                        viewportStartOffset = 0,
                        viewportEndOffset = 1000,
                        totalItemsCount = 5,
                        targetTopOffset = 700,
                        targetHeight = 200,
                    )
                },
                isScrollInProgress = { false },
                scrollToItem = { _, _ -> },
                runScrollSession = { block ->
                    // Simulate Compose MutatorMutex cancelling the Default-priority scroll session
                    // when user input arrives during the inter-round frame gap while the outer coroutine
                    // stays active.
                    block { delta ->
                        scrollRounds++
                        delta
                    }
                },
                awaitNextFrame = {
                    throw CancellationException("MutatorMutex interrupted by user drag")
                },
            ),
        )

        assertEquals(CenterItemOutcome.UserInterrupted, outcome)
        assertEquals(1, scrollRounds)
    }

    @Test fun `centerLazyItem propagates real coroutine cancellation`() = runBlocking {
        val enteredFrameWait = CompletableDeferred<Unit>()
        val releaseFrameWait = CompletableDeferred<Unit>()
        var propagatedCancellation = false

        val job = launch {
            try {
                centerLazyItem(
                    LazyCenterDriver(
                        resolveTarget = { ResolvedReturnTarget(index = 1, key = "movies/a.mp4") },
                        readGeometry = {
                            LazyViewportGeometry(
                                viewportStartOffset = 0,
                                viewportEndOffset = 1000,
                                totalItemsCount = 5,
                                targetTopOffset = 700,
                                targetHeight = 200,
                            )
                        },
                        isScrollInProgress = { false },
                        scrollToItem = { _, _ -> },
                        runScrollSession = { block -> block { delta -> delta } },
                        awaitNextFrame = {
                            enteredFrameWait.complete(Unit)
                            releaseFrameWait.await()
                        },
                    ),
                )
            } catch (_: CancellationException) {
                propagatedCancellation = true
            }
        }

        enteredFrameWait.await()
        job.cancel()
        job.join()

        assertTrue(propagatedCancellation)
    }
}
