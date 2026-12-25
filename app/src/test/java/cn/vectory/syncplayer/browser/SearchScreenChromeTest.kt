package cn.vectory.syncplayer.browser

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.browser.SearchViewModel.DisplayedSearchResult
import cn.vectory.syncplayer.browser.SearchViewModel.SearchInputKey
import cn.vectory.syncplayer.browser.SearchViewModel.SearchPhase
import cn.vectory.syncplayer.browser.SearchViewModel.SearchScope
import cn.vectory.syncplayer.browser.SearchViewModel.SearchState
import cn.vectory.syncplayer.data.model.BrowseItem
import io.mockk.every
import io.mockk.verify
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Search page chrome: pinned query field and scope filters, an independently
 * scrolling result area, and a light notice for files that cannot be opened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class, qualifiers = "w360dp-h640dp-mdpi")
class SearchScreenChromeTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val vm = mockk<SearchViewModel>(relaxed = true)
    /** The selection bar's own ViewModel; injected so no Hilt host is needed. */
    private val batchVm = mockk<FileBatchViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(FileBatchState())
    }
    private val query = MutableStateFlow("")
    private val scope = MutableStateFlow(SearchScope.ALL)
    private val state = MutableStateFlow(
        SearchState(SearchInputKey("", SearchScope.ALL, ""), null, SearchPhase.EMPTY_QUERY, null)
    )

    @Before fun setUp() {
        every { vm.query } returns query
        every { vm.searchScope } returns scope
        every { vm.searchState } returns state
        every { vm.error } returns MutableStateFlow(null)
        every { vm.deleteEvents } returns MutableSharedFlow()
        every { vm.searchFolder } returns ""
        every { vm.setQuery(any()) } answers { query.value = firstArg() }
        every { vm.setSearchScope(any()) } answers { scope.value = firstArg() }
    }

    private fun show(fontScale: Float = 1f) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale),
                LocalBatchViewModelFactory provides { batchVm },
            ) {
                MaterialTheme {
                    SearchScreen(
                        viewModel = vm,
                        onNavigateToFolder = {},
                        onNavigateToPlayer = { _, _ -> },
                        onBack = {},
                    )
                }
            }
        }
    }

    private fun publish(q: String, count: Int, s: SearchScope = SearchScope.ALL) {
        val key = SearchInputKey(q, s, "")
        state.value = SearchState(
            key,
            DisplayedSearchResult(
                key, 1L, (0 until count).map { BrowseItem(it.toLong(), "$q-item$it", "$q-item$it", false) }
            ),
            SearchPhase.READY,
            null,
        )
    }

    private fun scrollResultsTo(index: Int) = composeRule.onNode(hasScrollAction()).performScrollToIndex(index)

    @Test fun selectionToggleAnnouncesItsState() {
        show()
        fun announcedState(value: String) =
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)
        val toggle = composeRule.onNodeWithContentDescription(context.getString(R.string.browser_select_files))
        toggle.assert(announcedState(context.getString(R.string.browser_selection_state_off)))
        toggle.performClick()
        toggle.assert(announcedState(context.getString(R.string.browser_selection_state_on)))
        toggle.performClick()
        toggle.assert(announcedState(context.getString(R.string.browser_selection_state_off)))
    }

    @Test fun queryFieldStaysPinnedWhileResultsScroll() {
        query.value = "a"
        publish("a", 40)
        show()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()

        scrollResultsTo(30)

        composeRule.onNodeWithText("a-item30").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.search_scope_folders)).assertIsDisplayed()
    }

    @Test fun newQueryScrollsTheResultsBackToTop() {
        query.value = "a"
        publish("a", 40)
        show()
        scrollResultsTo(30)

        composeRule.runOnIdle { query.value = "b"; publish("b", 40) }

        composeRule.onNodeWithText("b-item0").assertIsDisplayed()
    }

    @Test fun scopeChipsWrapInsteadOfClippingAtLargeFont() {
        query.value = "a"
        publish("a", 3)
        show(fontScale = 2f)

        composeRule.onNodeWithText(context.getString(R.string.search_scope_all)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.search_scope_files)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.search_scope_folders)).assertIsDisplayed()
        composeRule.onNodeWithText("a-item0").assertIsDisplayed()
    }

    @Test fun unsupportedFileTypeGivesALightNotice() {
        query.value = "n"
        val key = SearchInputKey("n", SearchScope.ALL, "")
        state.value = SearchState(
            key,
            DisplayedSearchResult(key, 1L, listOf(BrowseItem(5L, "notes.txt", "notes.txt", false))),
            SearchPhase.READY,
            null,
        )
        show()

        composeRule.onNodeWithText("notes").performClick()

        composeRule.onNodeWithText(context.getString(R.string.search_cannot_open_file)).assertIsDisplayed()
        // A notice only: the file name and path never reach the message.
        composeRule.onAllNodesWithText("notes.txt", substring = true).assertCountEquals(0)
    }

    @Test fun failedSearchKeepsTheRetryEntry() {
        query.value = "a"
        val key = SearchInputKey("a", SearchScope.ALL, "")
        state.value = SearchState(key, null, SearchPhase.FAILED, null)
        show()

        composeRule.onNodeWithText(context.getString(R.string.search_retry)).performClick()

        verify { vm.retrySearch() }
    }

    @Test fun scopeChangeIsForwardedToTheViewModel() {
        show()
        composeRule.onNodeWithText(context.getString(R.string.search_scope_folders)).performClick()
        composeRule.runOnIdle { assertEquals(SearchScope.FOLDERS_ONLY, scope.value) }
    }
}
