package cn.vectory.syncplayer.browser

import android.content.Context
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.model.MediaKind
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowseReturnFocusBundleAndViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>()
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val userPrefs = mockk<UserPreferencesRepository>()
    private val fileOps = mockk<FileOperationsUseCase>(relaxed = true)
    private val undoDeleteUseCase = mockk<UndoDeleteUseCase>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { syncRelationRepository.getAllWithSourceFlow() } returns MutableStateFlow(emptyList())
        every { syncSourceRepository.getAllFlow() } returns MutableStateFlow(emptyList())
        every { videoRepository.getAllItemsFlow() } returns MutableStateFlow(emptyList())
        every { videoRepository.hasAnyItemsFlow() } returns MutableStateFlow(false)
        every { userPrefs.onboardingDismissed } returns MutableStateFlow(false)
        coEvery { userPrefs.getDefaultSortMode() } returns "FILENAME_ASC"
        coEvery { userPrefs.getDefaultFilter() } returns "ALL"
        coEvery { userPrefs.getViewMode() } returns "LIST"
        coEvery { userPrefs.getGridColumns() } returns 3
        coEvery { userPrefs.getBrowseMode() } returns "DIRECTORY"
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createVm(savedStateHandle: SavedStateHandle = SavedStateHandle()) = BrowserViewModel(
        videoRepository = videoRepository,
        playbackRepository = playbackRepository,
        syncRelationRepository = syncRelationRepository,
        syncSourceRepository = syncSourceRepository,
        userPrefs = userPrefs,
        fileOps = fileOps,
        undoDeleteUseCase = undoDeleteUseCase,
        savedStateHandle = savedStateHandle,
        context = context,
    )

    @Test
    fun `clearing folder removes positions across browse and view modes only for that folder`() {
        val vm = createVm()
        val key = "DIRECTORY:LIST\u0000folder"
        val other = "DIRECTORY:LIST\u0000other"
        vm.saveScrollPosition(key, 4, 5)
        vm.saveScrollPosition(other, 8, 9)
        vm.clearScrollPosition("folder")
        assertNull(vm.getScrollPosition(key))
        assertEquals(8 to 9, vm.getScrollPosition(other))
    }

    @Test
    fun `scroll cache evicts oldest positions and retains recent ones`() {
        val vm = createVm()
        repeat(101) { vm.saveScrollPosition("folder$it", it, 0) }
        assertNull(vm.getScrollPosition("folder0"))
        assertEquals(100 to 0, vm.getScrollPosition("folder100"))
    }

    @Test
    fun `ReturnFocusTarget round-trips through Bundle including optional sort metadata`() {
        val original = ReturnFocusTarget(
            mediaId = 42L,
            mediaKind = MediaKind.IMAGE,
            expectedFolder = "trips/2026",
            requestId = "req-42",
            leftNeighborIds = longArrayOf(41L, 40L),
            rightNeighborIds = longArrayOf(43L, 44L),
            fileName = "sunset.jpg",
            relativePath = "trips/2026/sunset.jpg",
            fileSize = 4096L,
            duration = null,
            dateTaken = 1_700_000_000_000L,
        )
        val decoded = original.toBundle().toReturnFocusTarget()
        assertEquals(original, decoded)

        val minimal = ReturnFocusTarget(
            mediaId = 43L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "",
            requestId = "req-43",
        )
        assertEquals(minimal, minimal.toBundle().toReturnFocusTarget())
    }

    @Test
    fun `malformed Bundle returns null`() {
        assertNull(Bundle().toReturnFocusTarget())

        val invalidKind = Bundle().apply {
            putLong("mediaId", 10L)
            putString("mediaKind", "NOT_A_KIND")
            putString("expectedFolder", "")
            putString("requestId", "req-1")
        }
        assertNull(invalidKind.toReturnFocusTarget())

        val missingRequestId = Bundle().apply {
            putLong("mediaId", 10L)
            putString("mediaKind", MediaKind.VIDEO.name)
            putString("expectedFolder", "")
        }
        assertNull(missingRequestId.toReturnFocusTarget())
    }

    @Test
    fun `backStackEntry SavedStateHandle observes, consumes by requestId, and receives next write`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val backStackSavedState = SavedStateHandle()
        val observed = mutableListOf<ReturnFocusTarget?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            backStackSavedState.observeReturnFocusBundle().collect { bundle ->
                observed += bundle?.toReturnFocusTarget()
            }
        }
        runCurrent()
        assertEquals(listOf<ReturnFocusTarget?>(null), observed)

        val first = ReturnFocusTarget(
            mediaId = 7L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            requestId = "req-1",
            leftNeighborIds = longArrayOf(6L),
            rightNeighborIds = longArrayOf(8L),
            fileName = "clip.mp4",
            relativePath = "movies/clip.mp4",
            fileSize = 1024L,
            duration = 5_000L,
        )
        backStackSavedState[RETURN_FOCUS_BUNDLE_KEY] = first.toBundle()
        runCurrent()
        assertEquals(first, observed.last())

        // Mismatched requestId must NOT consume the current entry
        assertEquals(false, backStackSavedState.consumeReturnFocus("stale-req"))
        runCurrent()
        assertEquals(first, observed.last())

        // Matching requestId consumes via set(null)
        assertEquals(true, backStackSavedState.consumeReturnFocus("req-1"))
        runCurrent()
        assertNull(observed.last())
        assertNull(backStackSavedState.get<Bundle>(RETURN_FOCUS_BUNDLE_KEY))

        // Regression: writing a new requestId under the same key still reaches collectors
        val second = ReturnFocusTarget(
            mediaId = 9L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            requestId = "req-2",
            leftNeighborIds = longArrayOf(8L),
            rightNeighborIds = longArrayOf(),
        )
        backStackSavedState[RETURN_FOCUS_BUNDLE_KEY] = second.toBundle()
        runCurrent()
        assertEquals(second, observed.last())
    }

    private fun stubMoviesFolder(vararg items: VideoItemEntity) {
        every { playbackRepository.getByFolderFlow(any()) } returns MutableStateFlow(emptyList())
        every { videoRepository.getSubFolders(any()) } returns flowOf(emptyList())
        every { videoRepository.getItemsInFolder("movies") } returns flowOf(items.toList())
        coEvery { videoRepository.getChildVideoStats(any()) } returns emptyList()
        coEvery { videoRepository.getDirectChildFolderHasSubFolders(any(), any()) } returns emptyMap()
    }

    @Test
    fun mediaReturnDrawsPreviousListUntilLiveRowsReplaceIt() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        stubMoviesFolder(VideoItemEntity(id = 1L, relativePath = "movies/a.mp4", fileName = "a.mp4", fileSize = 1L))
        val vm = createVm()
        vm.setFolder("movies")
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.browseItemsSnapshot.collect {}
        }
        runCurrent()
        waitUntil { vm.browseItemsSnapshot.value.items.size == 1 }
        val original = vm.browseItemsSnapshot.value
        assertEquals(listOf(1L), vm.prepareMediaLaunch(original, video = true))
        collector.cancel()
        advanceTimeBy(60_000)
        val inactive = vm.browseItemsSnapshot.value
        assertEquals(false, inactive.ready)
        assertEquals(original, vm.displaySnapshot(inactive))
        assertEquals(false, vm.acceptsInteraction(original))

        stubMoviesFolder()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.browseItemsSnapshot.collect {} }
        runCurrent()
        waitUntil { vm.browseItemsSnapshot.value.ready }
        assertEquals(0, vm.displaySnapshot(vm.browseItemsSnapshot.value).items.size)
        vm.clearMediaLaunchSnapshot()
        assertEquals(inactive, vm.displaySnapshot(inactive))
    }

    @Test
    fun `captureMediaLaunchSnapshot enables Tier 2 interpolation until cleared`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        stubMoviesFolder(
            VideoItemEntity(id = 1L, relativePath = "movies/a.mp4", fileName = "a.mp4", fileSize = 100L),
            VideoItemEntity(id = 2L, relativePath = "movies/m.mp4", fileName = "m.mp4", fileSize = 200L),
            VideoItemEntity(id = 3L, relativePath = "movies/z.mp4", fileName = "z.mp4", fileSize = 300L),
        )

        val vm = createVm()
        vm.setFolder("movies")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.browseItems.collect {} }
        advanceTimeBy(301)

        waitUntil { vm.browseItems.value.size >= 3 }
        assertEquals(3, vm.browseItems.value.size)

        vm.captureMediaLaunchSnapshot()

        val remaining = listOf(
            BrowseItem(name = "a.mp4", relativePath = "movies/a.mp4", isDirectory = false, videoItemId = 1L),
            BrowseItem(name = "z.mp4", relativePath = "movies/z.mp4", isDirectory = false, videoItemId = 3L),
        )
        val removedTarget = ReturnFocusTarget(
            mediaId = 2L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            requestId = "req-snap",
        )
        // With snapshot, Tier 2 interpolates "m.mp4" between "a.mp4"(0) and "z.mp4"(1) -> index 1
        assertEquals(1, vm.resolveReturnFocusIndex(remaining, removedTarget))

        // After clearMediaLaunchSnapshot, snapshot is empty; without persisted sort fields,
        // fallback drops to Tier 4 (lastIndex = 1).
        vm.clearMediaLaunchSnapshot()
        val targetBeforeAll = ReturnFocusTarget(
            mediaId = 1L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            requestId = "req-after",
        )
        val onlyZ = listOf(
            BrowseItem(name = "m.mp4", relativePath = "movies/m.mp4", isDirectory = false, videoItemId = 2L),
            BrowseItem(name = "z.mp4", relativePath = "movies/z.mp4", isDirectory = false, videoItemId = 3L),
        )
        assertEquals(1, vm.resolveReturnFocusIndex(onlyZ, targetBeforeAll))
    }

    @Test
    fun `resolveReturnFocusIndex uses browseItemsSortMode during 300ms sort debounce window`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        // Opposite order under FILENAME_ASC ([a(300), m(200), z(100)]) vs FILE_SIZE_ASC ([z(100), m(200), a(300)])
        stubMoviesFolder(
            VideoItemEntity(id = 1L, relativePath = "movies/a.mp4", fileName = "a.mp4", fileSize = 300L),
            VideoItemEntity(id = 2L, relativePath = "movies/m.mp4", fileName = "m.mp4", fileSize = 200L),
            VideoItemEntity(id = 3L, relativePath = "movies/z.mp4", fileName = "z.mp4", fileSize = 100L),
        )

        val vm = createVm()
        vm.setFolder("movies")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.browseItems.collect {} }
        advanceTimeBy(301)

        waitUntil { vm.browseItems.value.size >= 3 }
        assertEquals(BrowserViewModel.SortMode.FILENAME_ASC, vm.browseItemsSortMode.value)

        // Flip sortMode to FILE_SIZE_ASC without letting the 300ms debounce fire yet.
        vm.setSortMode(BrowserViewModel.SortMode.FILE_SIZE_ASC)
        assertEquals(BrowserViewModel.SortMode.FILE_SIZE_ASC, vm.sortMode.value)
        assertEquals(BrowserViewModel.SortMode.FILENAME_ASC, vm.browseItemsSortMode.value)

        // Current list is still in FILENAME_ASC order: [a.mp4(300), z.mp4(100)].
        // Target "b.mp4"(size=50) belongs at index 1 under FILENAME_ASC (after a.mp4, before z.mp4),
        // whereas under FILE_SIZE_ASC it would wrongly resolve to index 0 (before a.mp4(300)).
        val currentFilenameOrdered = listOf(
            BrowseItem(
                name = "a.mp4",
                relativePath = "movies/a.mp4",
                isDirectory = false,
                videoItemId = 1L,
                fileSize = 300L,
            ),
            BrowseItem(
                name = "z.mp4",
                relativePath = "movies/z.mp4",
                isDirectory = false,
                videoItemId = 3L,
                fileSize = 100L,
            ),
        )
        val removedTarget = ReturnFocusTarget(
            mediaId = 99L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            requestId = "req-debounce",
            fileName = "b.mp4",
            relativePath = "movies/b.mp4",
            fileSize = 50L,
        )
        assertEquals(1, vm.resolveReturnFocusIndex(currentFilenameOrdered, removedTarget))

        // After debounce completes, browseItemsSortMode catches up to FILE_SIZE_ASC.
        advanceTimeBy(301)
        waitUntil { vm.browseItemsSortMode.value == BrowserViewModel.SortMode.FILE_SIZE_ASC }
        assertEquals(BrowserViewModel.SortMode.FILE_SIZE_ASC, vm.browseItemsSortMode.value)
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }
}
