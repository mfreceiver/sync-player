package cn.vectory.syncplayer.sync

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import cn.vectory.syncplayer.NoOpTestApp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncPlanReviewComposeTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun reviewUsesSelectedCountsAndDisappearsWhenItsPlanChanges() {
        // 合并计划：删除类合计 3（本机副本 2 + 两端永久 1），永久删除是其中的子集。
        val summary = PlanSummary(2, 20, 3, 30, 4, PlanDiff(1, 2, 1, 3), permanentCount = 1)
        val ready = mutableStateOf(SyncPreviewState.Ready(1, summary))
        val review = mutableStateOf<Long?>(1L)
        var confirmations = 0

        composeRule.setContent {
            MaterialTheme {
                SyncPlanReviewDialog(ready.value, review.value, { confirmations++ }, {})
            }
        }
        composeRule.onNode(SemanticsMatcher.expectValue(PlanReviewSummaryKey, summary), useUnmergedTree = true)
            .assertExists()

        composeRule.runOnIdle { ready.value = SyncPreviewState.Ready(2, summary.copy(deleteCount = 0)) }
        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, confirmations)

        composeRule.runOnIdle { review.value = 2L }
        composeRule.onNode(SemanticsMatcher.expectValue(PlanReviewSummaryKey, ready.value.summary), useUnmergedTree = true)
            .assertExists()
        composeRule.runOnIdle { review.value = null }
        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, confirmations)
    }
}
