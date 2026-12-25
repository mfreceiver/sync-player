package cn.vectory.syncplayer.browser

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.ui.state.SubscriptionState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Anti-flicker: a same-folder transition keeps the last actionable rows under a refresh line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowserRetainedListTest {
    @get:Rule val compose = createComposeRule()
    private val model = mockk<BrowserViewModel>(relaxed = true)
    private val items = (1..60).map { BrowseItem(it.toLong(), "folder$it", "folder$it", true) }
    private val snapshot = MutableStateFlow(
        BrowserContentCoordinator.BrowseItemsSnapshot(items = items, ready = true),
    )
    private val filter = MutableStateFlow(BrowserViewModel.BrowseFilter.ALL)
    private val currentFolder = MutableStateFlow("")
    private val retained = MutableStateFlow<List<BrowseItem>?>(null)
    private var consumed: String? = null
    private val searchDescription
        get() = ApplicationProvider.getApplicationContext<Context>().getString(R.string.browser_search)

    private fun showScreen(pendingReturnFocus: ReturnFocusTarget? = null) {
        every { model.displaySnapshot(any()) } answers { firstArg() }
        every { model.acceptsInteraction(any()) } returns true
        every { model.retainedListItems(any(), any()) } answers { retained.value }
        every { model.browseItemsSnapshot } returns snapshot
        every { model.contentSubscriptionFailed } returns MutableStateFlow(false)
        every { model.startupState } returns MutableStateFlow(
            SubscriptionState.Ready(BrowserStartupData(FirstRunState.READY, true, false))
        )
        every { model.hiddenByFilterCount } returns MutableStateFlow(0)
        every { model.firstRelationId } returns MutableStateFlow(null)
        every { model.currentRelationId } returns MutableStateFlow(null)
        every { model.sortMode } returns MutableStateFlow(BrowserViewModel.SortMode.FILENAME_ASC)
        every { model.filter } returns filter
        every { model.browseMode } returns MutableStateFlow(BrowserViewModel.BrowseMode.DIRECTORY)
        every { model.starFilterValue } returns MutableStateFlow(0)
        every { model.starFilterMode } returns MutableStateFlow(BrowserViewModel.StarFilterMode.OFF)
        every { model.currentFolder } returns currentFolder
        every { model.error } returns MutableStateFlow(null)
        every { model.viewMode } returns MutableStateFlow(BrowserViewModel.ViewMode.LIST)
        every { model.gridColumns } returns MutableStateFlow(2)
        every { model.getScrollPosition(any()) } returns null
        compose.setContent {
            MaterialTheme {
                BrowserScreen(
                    viewModel = model,
                    pendingReturnFocus = pendingReturnFocus,
                    onConsumeReturnFocus = { consumed = it },
                    onNavigateToPlayer = { _, _ -> },
                    onNavigateToSearch = {},
                    onNavigateToPlaybackSettings = {},
                    onNavigateToSyncPreview = {},
                    onNavigateToCreateSyncSource = {},
                    onNavigateToCreateSyncRelation = {},
                )
            }
        }
    }

    /** The new filter has been chosen but no snapshot for it exists yet (debounce window). */
    private fun enterFilterTransition() {
        compose.runOnIdle {
            retained.value = items
            snapshot.value = BrowserContentCoordinator.BrowseItemsSnapshot()
            filter.value = BrowserViewModel.BrowseFilter.MEDIA_ONLY
        }
    }

    private fun indicator() = compose.onNodeWithTag(BROWSE_REFRESH_INDICATOR_TAG, useUnmergedTree = true)

    @Test fun filterChangeKeepsLastActionableRowsUnderRefreshIndicator() {
        showScreen()
        compose.onNode(hasScrollAction()).assertIsDisplayed()
        indicator().assertDoesNotExist()

        enterFilterTransition()
        compose.onNode(hasScrollAction()).assertIsDisplayed()
        indicator().assertIsDisplayed()

        compose.runOnIdle {
            snapshot.value = BrowserContentCoordinator.BrowseItemsSnapshot(
                items = items.take(1), filter = BrowserViewModel.BrowseFilter.MEDIA_ONLY, ready = true,
            )
        }
        compose.onNode(hasScrollAction()).assertIsDisplayed()
        indicator().assertDoesNotExist()
    }

    @Test fun folderSwitchKeepsSpinnerWithoutRetainedRowsOrIndicator() {
        showScreen()
        compose.runOnIdle { currentFolder.value = "sub" }
        compose.onNode(hasScrollAction()).assertDoesNotExist()
        indicator().assertDoesNotExist()
    }

    @Test fun retainedRowsStayOnScreenButDoNotDispatch() {
        showScreen()
        val firstFolder = compose.onAllNodesWithText("folder1").filter(hasClickAction())[0]
        firstFolder.performClick()
        compose.runOnIdle { verify(exactly = 1) { model.setFolder("folder1") } }

        enterFilterTransition()
        firstFolder.assertIsDisplayed().performClick()
        compose.runOnIdle { verify(exactly = 1) { model.setFolder("folder1") } }
    }

    @Test fun topActionsStayReachableWhileRowsAreRetained() {
        showScreen()
        enterFilterTransition()
        compose.onNodeWithContentDescription(searchDescription).assertIsDisplayed()
        indicator().assertIsDisplayed()
    }

    @Test fun returnFocusWaitsForTheLiveListNotRetainedRows() {
        val target = ReturnFocusTarget(mediaId = 1L, mediaKind = MediaKind.VIDEO, expectedFolder = "")
        retained.value = items
        filter.value = BrowserViewModel.BrowseFilter.MEDIA_ONLY
        showScreen(pendingReturnFocus = target)
        compose.onNode(hasScrollAction()).assertIsDisplayed()
        compose.runOnIdle { assertNull("retained rows must not consume the request", consumed) }

        compose.runOnIdle {
            snapshot.value = BrowserContentCoordinator.BrowseItemsSnapshot(
                items = items, filter = BrowserViewModel.BrowseFilter.MEDIA_ONLY, ready = true,
            )
        }
        compose.runOnIdle { assertEquals(target.requestId, consumed) }
    }
}
