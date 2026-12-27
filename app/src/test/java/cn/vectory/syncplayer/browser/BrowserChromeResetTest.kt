package cn.vectory.syncplayer.browser

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.ui.state.SubscriptionState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowserChromeResetTest {
    @get:Rule val compose = createComposeRule()
    private val model = mockk<BrowserViewModel>(relaxed = true)
    private val items = (1..60).map { BrowseItem(it.toLong(), "folder$it", "folder$it", true) }
    private val snapshot = MutableStateFlow(BrowserContentCoordinator.BrowseItemsSnapshot(items = items, ready = true))
    private val failed = MutableStateFlow(false)
    private var searches = 0
    private val searchDescription
        get() = ApplicationProvider.getApplicationContext<Context>().getString(R.string.browser_search)

    private fun showScreen(preview: BrowserContentCoordinator.BrowseItemsSnapshot? = null) {
        every { model.displaySnapshot(any()) } answers {
            val live = firstArg<BrowserContentCoordinator.BrowseItemsSnapshot>()
            if (live.ready) live else preview ?: live
        }
        every { model.browseItemsSnapshot } returns snapshot
        every { model.contentSubscriptionFailed } returns failed
        every { model.startupState } returns MutableStateFlow(
            SubscriptionState.Ready(BrowserStartupData(FirstRunState.READY, true, false))
        )
        every { model.hiddenByFilterCount } returns MutableStateFlow(0)
        every { model.firstRelationId } returns MutableStateFlow(null)
        every { model.currentRelationId } returns MutableStateFlow(null)
        every { model.sortMode } returns MutableStateFlow(BrowserViewModel.SortMode.FILENAME_ASC)
        every { model.filter } returns MutableStateFlow(BrowserViewModel.BrowseFilter.ALL)
        every { model.browseMode } returns MutableStateFlow(BrowserViewModel.BrowseMode.DIRECTORY)
        every { model.starFilterValue } returns MutableStateFlow(0)
        every { model.starFilterMode } returns MutableStateFlow(BrowserViewModel.StarFilterMode.OFF)
        every { model.currentFolder } returns MutableStateFlow("")
        every { model.error } returns MutableStateFlow(null)
        every { model.viewMode } returns MutableStateFlow(BrowserViewModel.ViewMode.LIST)
        every { model.gridColumns } returns MutableStateFlow(2)
        every { model.getScrollPosition(any()) } returns null
        compose.setContent {
            MaterialTheme {
                BrowserScreen(viewModel = model, onNavigateToPlayer = { _, _ -> },
                    onNavigateToSearch = { searches++ }, onNavigateToPlaybackSettings = {},
                    onNavigateToSyncPreview = {}, onNavigateToCreateSyncSource = {},
                    onNavigateToCreateSyncRelation = {})
            }
        }
    }

    private fun hideByScrolling() {
        compose.onNodeWithContentDescription(searchDescription).assertIsDisplayed()
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val bounds = compose.onNodeWithContentDescription(searchDescription).fetchSemanticsNode().boundsInRoot
        assertTrue("scroll must move the search action above the viewport: $bounds", bounds.bottom <= 0f)
    }

    private fun assertSearchWorks() {
        compose.onNodeWithContentDescription(searchDescription).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, searches) }
    }

    @Test fun mediaReturnShowsScrollablePreviewUntilFreshEmptyResult() {
        val preview = snapshot.value
        snapshot.value = BrowserContentCoordinator.BrowseItemsSnapshot()
        showScreen(preview)
        compose.onNode(hasScrollAction()).assertIsDisplayed()
        compose.runOnIdle { snapshot.value = preview.copy(items = emptyList()) }
        compose.onNode(hasScrollAction()).assertDoesNotExist()
        assertSearchWorks()
    }

    @Test fun headerTracksSmallReversalBeforeFingerLifts() {
        showScreen()
        val list = compose.onNode(hasScrollAction())
        fun headerBottom() = compose.onNodeWithContentDescription(searchDescription)
            .fetchSemanticsNode().boundsInRoot.bottom
        val initial = headerBottom()
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, -viewConfiguration.touchSlop - 24f))
        }
        val dragged = headerBottom()
        list.performTouchInput { moveBy(Offset(0f, 8f)) }
        val reversed = headerBottom()
        list.performTouchInput { up() }
        assertEquals(initial - 24f, dragged, 2f)
        assertEquals(dragged + 8f, reversed, 2f)
    }

    @Test fun emptySameFolderRestoresSearch() {
        showScreen()
        hideByScrolling()
        compose.runOnIdle { snapshot.value = snapshot.value.copy(items = emptyList()) }
        assertSearchWorks()
    }

    @Test fun subscriptionErrorRestoresSearch() {
        showScreen()
        hideByScrolling()
        compose.runOnIdle { failed.value = true }
        assertSearchWorks()
    }

    @Test fun oneRemainingItemRestoresSearch() {
        showScreen()
        hideByScrolling()
        compose.runOnIdle { snapshot.value = snapshot.value.copy(items = items.take(1)) }
        assertSearchWorks()
    }
}
