package cn.vectory.syncplayer.navigation

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.browser.RETURN_FOCUS_BUNDLE_KEY
import cn.vectory.syncplayer.browser.toReturnFocusTarget
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.model.MediaKind
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class AppNavHostReturnFocusTest {

    @Test
    fun `exitMediaToOrigin publishes target with sort fallback fields and guards against re-entrancy`() {
        val browserSavedState = SavedStateHandle()
        val browserEntry = mockk<NavBackStackEntry>()
        val playerEntry = mockk<NavBackStackEntry>()
        val navController = mockk<NavHostController>(relaxed = true)

        var currentEntry: NavBackStackEntry? = playerEntry
        every { browserEntry.savedStateHandle } returns browserSavedState
        every { navController.currentBackStackEntry } answers { currentEntry }
        every { navController.getBackStackEntry(Route.Browser.route) } returns browserEntry
        every { navController.popBackStack(Route.Browser.route, false) } answers {
            currentEntry = browserEntry
            true
        }

        val exitEntity = VideoItemEntity(
            id = 20L,
            relativePath = "movies/b.mp4",
            fileName = "b.mp4",
            fileSize = 2048L,
            duration = 12_000L,
            dateTaken = null,
        )
        val request = MediaExitRequest(
            fromRoute = "browser",
            mediaId = 20L,
            mediaKind = MediaKind.VIDEO,
            expectedFolder = "movies",
            queueIds = listOf(10L, 20L, 30L),
            exitItem = exitEntity,
        )

        val firstExit = exitMediaToOrigin(navController, playerEntry, request)
        assertTrue(firstExit)

        val published = requireNotNull(
            browserSavedState.get<Bundle>(RETURN_FOCUS_BUNDLE_KEY)?.toReturnFocusTarget(),
        )
        assertEquals(20L, published.mediaId)
        assertEquals(MediaKind.VIDEO, published.mediaKind)
        assertEquals("movies", published.expectedFolder)
        assertArrayEquals(longArrayOf(10L), published.leftNeighborIds)
        assertArrayEquals(longArrayOf(30L), published.rightNeighborIds)
        assertEquals("b.mp4", published.fileName)
        assertEquals("movies/b.mp4", published.relativePath)
        assertEquals(2048L, published.fileSize)
        assertEquals(12_000L, published.duration)
        assertNull(published.dateTaken)

        // Rapid second tap while popping must be rejected by the currentBackStackEntry guard
        val firstRequestId = published.requestId
        val secondExit = exitMediaToOrigin(navController, playerEntry, request)
        assertFalse(secondExit)
        assertEquals(
            firstRequestId,
            browserSavedState.get<Bundle>(RETURN_FOCUS_BUNDLE_KEY)?.toReturnFocusTarget()?.requestId,
        )
        verify(exactly = 1) { navController.popBackStack(Route.Browser.route, false) }
    }

    @Test
    fun `exitMediaToOrigin during queue restore publishes route mediaId without metadata`() {
        val browserSavedState = SavedStateHandle()
        val browserEntry = mockk<NavBackStackEntry>()
        val viewerEntry = mockk<NavBackStackEntry>()
        val navController = mockk<NavHostController>(relaxed = true)

        every { browserEntry.savedStateHandle } returns browserSavedState
        every { navController.currentBackStackEntry } returns viewerEntry
        every { navController.getBackStackEntry(Route.Browser.route) } returns browserEntry
        every { navController.popBackStack(Route.Browser.route, false) } returns true

        val handled = exitMediaToOrigin(
            navController = navController,
            entry = viewerEntry,
            request = MediaExitRequest(
                fromRoute = "browser",
                mediaId = 55L,
                mediaKind = MediaKind.IMAGE,
                expectedFolder = "photos",
            ),
        )
        assertTrue(handled)

        val published = requireNotNull(
            browserSavedState.get<Bundle>(RETURN_FOCUS_BUNDLE_KEY)?.toReturnFocusTarget(),
        )
        assertEquals(55L, published.mediaId)
        assertEquals(MediaKind.IMAGE, published.mediaKind)
        assertEquals("photos", published.expectedFolder)
        assertNull(published.fileName)
        assertNull(published.fileSize)
    }

    @Test
    fun `exitMediaToOrigin from search pops to search without writing browser return focus`() {
        val browserSavedState = SavedStateHandle()
        val browserEntry = mockk<NavBackStackEntry>()
        val playerEntry = mockk<NavBackStackEntry>()
        val navController = mockk<NavHostController>(relaxed = true)

        every { browserEntry.savedStateHandle } returns browserSavedState
        every { navController.currentBackStackEntry } returns playerEntry
        every { navController.getBackStackEntry(Route.Browser.route) } returns browserEntry
        every { navController.popBackStack(Route.Search.route, false) } returns true

        val handled = exitMediaToOrigin(
            navController = navController,
            entry = playerEntry,
            request = MediaExitRequest(
                fromRoute = "search",
                mediaId = 99L,
                mediaKind = MediaKind.VIDEO,
                expectedFolder = "",
                queueIds = listOf(99L),
            ),
        )
        assertTrue(handled)
        assertNull(browserSavedState.get<Bundle>(RETURN_FOCUS_BUNDLE_KEY))
        verify(exactly = 1) { navController.popBackStack(Route.Search.route, false) }
    }
}
