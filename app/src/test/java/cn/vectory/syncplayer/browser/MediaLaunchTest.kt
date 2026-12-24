package cn.vectory.syncplayer.browser

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.local.dao.VideoItemDao.VideoItemWithPlayback
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaLaunchTest {
    @Test
    fun `large mixed list preserves queue order and captures all media for return focus`() = runTest {
        val items = (0 until 20_000).map { index ->
            BrowseItem(name = if (index % 2 == 0) "$index.mp4" else "$index.jpg",
                relativePath = "media/$index", isDirectory = false, videoItemId = index.toLong())
        }
        val videos = buildMediaLaunch(items, video = true, capture = true)
        val images = buildMediaLaunch(items, video = false, capture = false)
        assertEquals(10_000, videos.ids.size)
        assertEquals(listOf(0L, 2L, 4L), videos.ids.take(3))
        assertEquals(20_000, videos.itemsById.size)
        assertEquals(items[19_999], videos.itemsById[19_999L])
        assertEquals(10_000, images.ids.size)
        assertEquals(listOf(1L, 3L, 5L), images.ids.take(3))
        assertTrue(images.itemsById.isEmpty())
    }

    @Test
    fun `search rejects changed input while large queue is being prepared`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val repository = mockk<VideoRepository>()
            val relations = mockk<SyncRelationRepository>()
            val rows = (0 until 10_000).map { index ->
                VideoItemWithPlayback(
                    id = index.toLong(), relativePath = "media/$index.mp4", fileName = "$index.mp4",
                    fileSize = 1L, duration = null, width = null, height = null, bitrate = null,
                    frameRate = null, audioGainDb = null, star = 0, mediaType = "VIDEO",
                    dateTaken = null, playbackPosition = 0L, playbackDuration = 0L,
                    isCompleted = false, isTrashed = false,
                )
            }
            every { relations.getAllWithSourceFlow() } returns flowOf(emptyList())
            every { repository.getParentPathsInFolder(any()) } returns flowOf(emptyList())
            every { repository.searchByFileNameInFolder(any(), any()) } returns flowOf(rows)
            val vm = SearchViewModel(SavedStateHandle(), repository, relations, mockk(relaxed = true),
                mockk(relaxed = true), mockk<Context>(relaxed = true), StandardTestDispatcher(testScheduler))
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.searchState.collect {}
            }
            try {
                vm.setQuery("mp4")
                advanceTimeBy(301)
                runCurrent()
                val rendered = requireNotNull(vm.searchState.value.displayedResult)
                assertEquals(10_000, rendered.items.size)
                val launch = async(start = CoroutineStart.UNDISPATCHED) { vm.prepareMediaLaunch(rendered, true) }
                assertFalse(launch.isCompleted)
                vm.setQuery("other")
                runCurrent()
                assertNull(launch.await())
            } finally {
                collector.cancelAndJoin()
                vm.viewModelScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `construction stops when cancelled during a large traversal`() = runTest {
        var visited = 0
        val task = async(start = CoroutineStart.LAZY) {
            val job = requireNotNull(currentCoroutineContext()[Job])
            val items = object : AbstractList<BrowseItem>() {
                override val size = 10_000
                override fun get(index: Int): BrowseItem {
                    visited++
                    if (index == 300) job.cancel()
                    return BrowseItem(name = "$index.mp4", relativePath = "$index.mp4",
                        isDirectory = false, videoItemId = index.toLong())
                }
            }
            buildMediaLaunch(items, true, true)
        }
        task.start()
        runCurrent()
        assertTrue(task.isCancelled)
        assertTrue(visited < 10_000)
    }
}
