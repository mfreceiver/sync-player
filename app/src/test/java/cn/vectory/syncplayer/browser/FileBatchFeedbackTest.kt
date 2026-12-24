package cn.vectory.syncplayer.browser

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.glass.GlassScaffold
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import cn.vectory.syncplayer.NoOpTestApp
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class FileBatchFeedbackTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun batchActionsStayAboveIme() {
        val vm = mockk<FileBatchViewModel>(relaxed = true)
        every { vm.state } returns MutableStateFlow(FileBatchState())
        composeRule.setContent {
            GlassScaffold(topBar = { Box(Modifier.fillMaxWidth().height(40.dp).testTag("top")) },
                snackbarHost = { Box(Modifier.fillMaxWidth().height(30.dp).testTag("snackbar")) }, bottomBar = {
                FileBatchBar(emptySet(), listOf(1L), emptyList(), {}, vm, snackbarHostState = SnackbarHostState())
            }) { padding ->
                LazyColumn(Modifier.fillMaxSize().testTag("list"), contentPadding = padding) {
                    items((0..29).toList()) { index ->
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("item$index"))
                    }
                }
            }
        }
        val rule = composeRule as AndroidComposeTestRule<*, *>
        val imeHeight = 160
        composeRule.runOnIdle {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeHeight))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(80, 0, 0, 40))
                .setVisible(WindowInsetsCompat.Type.ime(), true)
                .build().toWindowInsets()!!
            rule.activity.findViewById<View>(android.R.id.content).dispatchApplyWindowInsets(insets)
        }
        composeRule.waitForIdle()
        val rootHeight = rule.activity.findViewById<View>(android.R.id.content).height
        val label = rule.activity.getString(R.string.file_batch_select_all)
        val button = composeRule.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        val snackbar = composeRule.onNodeWithTag("snackbar").fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag("list").performScrollToIndex(29)
        val lastItem = composeRule.onNodeWithTag("item29").fetchSemanticsNode().boundsInRoot
        val top = composeRule.onNodeWithTag("top").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "batch action bottom=${button.bottom}, root=$rootHeight, ime=$imeHeight",
            button.bottom <= rootHeight - imeHeight,
        )
        assertTrue("snackbar must be above keyboard", snackbar.bottom <= rootHeight - imeHeight)
        assertTrue("last item must be above keyboard", lastItem.bottom <= rootHeight - imeHeight)
        assertTrue("top bar must clear side navigation", top.left >= 80)
        assertTrue("keyboard must not push top bar down", top.top < rootHeight - imeHeight)
    }

    @Test fun previousFailureIsVisibleWithoutMutatingNewSelection() {
        val vm = mockk<FileBatchViewModel>(relaxed = true)
        val result = FileBatchOutcome(setOf(1L), setOf(2L))
        every { vm.state } returns MutableStateFlow(FileBatchState(outcome = result, owner = Any()))
        var changes = 0
        composeRule.setContent {
            FileBatchBar(
                setOf(1L), listOf(1L), emptyList(), { changes++ }, vm,
                snackbarHostState = androidx.compose.material3.SnackbarHostState(),
            )
        }
        composeRule.onNode(isDialog()).assertExists()
        assertEquals(0, changes)
    }
}
