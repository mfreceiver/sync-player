package cn.vectory.syncplayer.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncReadOnlyPreviewTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun rowsHaveNoSelectionOrClickAction() {
        composeRule.setContent {
            Column {
                val types = listOf(SyncActionType.DOWNLOAD, SyncActionType.DELETE_LOCAL, SyncActionType.DELETE_BOTH)
                for (type in types) {
                    SyncActionItem(SyncAction(type, "item.mp4"))
                }
            }
        }
        composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
        composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }

    @Test
    fun onlyRunningCanStopAndTerminalCannotSubmit() {
        val state = mutableStateOf<SyncPreviewState>(SyncPreviewState.Running(1))
        var stops = 0
        var scans = 0
        var exits = 0
        var executions = 0
        composeRule.setContent {
            SyncPreviewActions(state.value, { exits++ }, { scans++ }, { stops++ }, { executions++ })
        }
        composeRule.onNode(hasClickAction()).performClick()
        assertEquals(1, stops)
        composeRule.runOnIdle { state.value = SyncPreviewState.Cancelling(1) }
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(0)
        composeRule.runOnIdle {
            state.value = SyncPreviewState.Finished(SyncRunResult(1, SyncRunOutcome.CANCELLED))
        }
        val buttons = composeRule.onAllNodes(hasClickAction()).assertCountEquals(2)
        buttons[0].performClick()
        buttons[1].performClick()
        assertEquals(1, exits)
        assertEquals(1, scans)
        assertEquals(0, executions)
    }
}
